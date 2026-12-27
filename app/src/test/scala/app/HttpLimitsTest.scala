package it.grypho.scala.keryx
package app

import engine.LimitSettings
import http.Admission
import org.scalatest.flatspec.AnyFlatSpec
import testkit.*

import scala.collection.mutable
import scala.concurrent.duration.*

/** F_0010: the HTTP server's per-address limits over the engine's limiters (DN8). */
class HttpLimitsTest extends AnyFlatSpec:

  private val settings = LimitSettings(ipPerMinute = 3, authFailures = 2, lockoutFor = 15.minutes,
                                       ignoredLogPerMinute = 1)

  "the HTTP limits" should "rate-limit each address" in {
    val limits = HttpLimits(settings, ManualClock())
    assert(Seq.fill(3)(limits.admit("10.0.0.1")).forall(_ == Admission.Allowed))
    assert(limits.admit("10.0.0.1") == Admission.RateLimited)
    assert(limits.admit("10.0.0.2") == Admission.Allowed)
  }

  it should "lock out an address after its authentication failures, until the lockout passes" in {
    val clock  = ManualClock()
    val limits = HttpLimits(settings, clock)
    limits.failed("10.0.0.1")
    limits.failed("10.0.0.1")
    assert(limits.admit("10.0.0.1") == Admission.LockedOut)
    clock.advance(15.minutes)
    assert(limits.admit("10.0.0.1") == Admission.Allowed)
  }

  it should "clear an address's failures on a success" in {
    val limits = HttpLimits(settings, ManualClock())
    limits.failed("10.0.0.1")
    limits.succeeded("10.0.0.1")
    limits.failed("10.0.0.1")
    assert(limits.admit("10.0.0.1") == Admission.Allowed)
  }

  it should "log ignored requests within the log's own limit" in {
    val lines  = mutable.Buffer.empty[String]
    val limits = HttpLimits(settings, ManualClock(), lines += _)
    limits.ignored("http 401 for 10.0.0.1")
    limits.ignored("http 401 for 10.0.0.1")
    assert(lines.toSeq == Seq("ignored: http 401 for 10.0.0.1"))
  }
