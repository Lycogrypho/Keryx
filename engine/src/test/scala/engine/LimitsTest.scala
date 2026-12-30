package it.grypho.scala.keryx
package engine

import core.*
import org.scalatest.flatspec.AnyFlatSpec
import testkit.*

import scala.collection.mutable
import scala.concurrent.duration.*

/** F_0009: the building blocks of the abuse limits (DN8). */
class LimitsTest extends AnyFlatSpec:

  private def alias(s: String): UserAlias = UserAlias.parse(s).fold(e => fail(e), identity)

  "a rate limiter" should "allow its capacity at once, then refuse" in {
    val limiter = RateLimiter[String](3, 1.minute, 100, ManualClock())
    assert(Seq.fill(3)(limiter.tryAcquire("a")) == Seq(true, true, true))
    assert(!limiter.tryAcquire("a"))
  }

  it should "refill one token every period divided by the capacity" in {
    val clock   = ManualClock()
    val limiter = RateLimiter[String](3, 1.minute, 100, clock)
    (1 to 3).foreach(_ => limiter.tryAcquire("a"))
    clock.advance(19.seconds)
    assert(!limiter.tryAcquire("a"))
    clock.advance(1.second)
    assert(limiter.tryAcquire("a"))
    assert(!limiter.tryAcquire("a"))
  }

  it should "keep each key apart" in {
    val limiter = RateLimiter[String](1, 1.minute, 100, ManualClock())
    assert(limiter.tryAcquire("a"))
    assert(limiter.tryAcquire("b"))
  }

  it should "refuse a new key while its table is full of busy keys, and purge idle ones" in {
    val clock   = ManualClock()
    val limiter = RateLimiter[String](2, 1.minute, 2, clock)
    limiter.tryAcquire("a")
    limiter.tryAcquire("b")
    assert(!limiter.tryAcquire("c"))
    clock.advance(30.seconds)
    assert(limiter.tryAcquire("c"))
    assert(limiter.size <= 2)
  }

  "a lockout" should "lock a key after its failures within the window, until the lock passes" in {
    val clock   = ManualClock()
    val lockout = Lockout[String](3, 10.minutes, 15.minutes, 100, clock)
    lockout.failed("ip")
    lockout.failed("ip")
    assert(lockout.allowed("ip"))
    lockout.failed("ip")
    assert(!lockout.allowed("ip"))
    clock.advance(15.minutes - 1.milli)
    assert(!lockout.allowed("ip"))
    clock.advance(1.milli)
    assert(lockout.allowed("ip"))
    lockout.failed("ip")
    assert(lockout.allowed("ip"), "the count starts again after a lock")
  }

  it should "forget failures older than the window" in {
    val clock   = ManualClock()
    val lockout = Lockout[String](2, 10.minutes, 15.minutes, 100, clock)
    lockout.failed("ip")
    clock.advance(10.minutes)
    lockout.failed("ip")
    assert(lockout.allowed("ip"))
  }

  it should "clear a key's failures on a success" in {
    val lockout = Lockout[String](2, 10.minutes, 15.minutes, 100, ManualClock())
    lockout.failed("ip")
    lockout.succeeded("ip")
    lockout.failed("ip")
    assert(lockout.allowed("ip"))
  }

  it should "not grow beyond its cap" in {
    val lockout = Lockout[String](1, 10.minutes, 15.minutes, 2, ManualClock())
    Seq("a", "b", "c").foreach(lockout.failed)
    assert(lockout.size == 2)
    assert(!lockout.allowed("a"))
    assert(lockout.allowed("c"), "a key past the cap is not tracked")
  }

  "a duplicate filter" should "recognise the same body between the same pair within the window" in {
    val clock  = ManualClock()
    val filter = DuplicateFilter(10.minutes, clock)
    val (a, b, c) = (alias("a"), alias("b"), alias("c"))
    assert(filter.claim(a, b, "ping"))
    clock.advance(9.minutes)
    assert(!filter.claim(a, b, "ping"))
    assert(filter.claim(a, b, "pong"))
    assert(filter.claim(a, c, "ping"))
    assert(filter.claim(b, a, "ping"))
    clock.advance(1.minute)
    assert(filter.claim(a, b, "ping"), "a refused duplicate must not extend the window")
  }

  it should "forget a body whose claim is given back (F_0051)" in {
    val filter = DuplicateFilter(10.minutes, ManualClock())
    val (a, b) = (alias("a"), alias("b"))
    assert(filter.claim(a, b, "ping"))
    filter.release(a, b, "ping")
    assert(filter.claim(a, b, "ping"))
  }

  it should "recognise nothing when its window is zero" in {
    val filter = DuplicateFilter(Duration.Zero, ManualClock())
    assert(filter.claim(alias("a"), alias("b"), "ping"))
    assert(filter.claim(alias("a"), alias("b"), "ping"))
  }

  "the ignored-request log" should "log up to its limit, then count the rest in its next line" in {
    val clock = ManualClock()
    val lines = mutable.Buffer.empty[String]
    val log   = IgnoredLog(2, clock, lines += _)
    (1 to 5).foreach(i => log.ignored(s"stranger $i"))
    assert(lines.toSeq == Seq("ignored: stranger 1", "ignored: stranger 2"))
    clock.advance(1.minute)
    log.ignored("stranger 6")
    assert(lines.drop(2).toSeq == Seq("ignored: stranger 6 (and 3 more not logged)"))
  }
