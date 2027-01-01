package it.grypho.scala.keryx
package engine

import core.*
import core.DeliveryOutcome.*
import org.scalatest.flatspec.AnyFlatSpec

import scala.concurrent.duration.*

/** F_0008: the circuit breaker per channel (DN7). */
class BreakersTest extends AnyFlatSpec:

  private val tg = Service(ChannelKind.Telegram)
  private def at(ms: Long): Timestamp = Timestamp.ofEpochMilli(ms)

  "a breaker" should "open after the threshold of consecutive transient or ambiguous failures" in {
    val b = Breakers(threshold = 3, openFor = 1.minute)
    assert(b.record(tg, Transient("reset", None), at(0)).isEmpty)
    assert(b.record(tg, Ambiguous("timeout"), at(1)).isEmpty)
    assert(b.allows(tg, at(2)))
    assert(b.record(tg, Transient("reset", None), at(2)).contains(BreakerChange.Opened(tg)))
    assert(!b.allows(tg, at(3)))
  }

  it should "count only consecutive failures: a sent or a permanent outcome resets them" in {
    val b = Breakers(threshold = 2, openFor = 1.minute)
    b.record(tg, Transient("reset", None), at(0))
    b.record(tg, Sent(), at(1))
    assert(b.record(tg, Transient("reset", None), at(2)).isEmpty)
    b.record(tg, Permanent("blocked"), at(3))
    assert(b.record(tg, Transient("reset", None), at(4)).isEmpty)
    assert(b.allows(tg, at(5)))
  }

  it should "allow a probe once the open period has passed, and close when it succeeds" in {
    val b = Breakers(threshold = 1, openFor = 1.minute)
    b.record(tg, Transient("reset", None), at(0))
    assert(!b.allows(tg, at(59_999)))
    assert(b.allows(tg, at(60_000)))
    assert(b.record(tg, Sent(), at(60_000)).contains(BreakerChange.Closed(tg)))
    assert(b.allows(tg, at(60_001)))
  }

  it should "stay open for another period when the probe fails" in {
    val b = Breakers(threshold = 1, openFor = 1.minute)
    b.record(tg, Transient("reset", None), at(0))
    assert(b.record(tg, Transient("reset", None), at(60_000)).isEmpty)
    assert(!b.allows(tg, at(119_999)))
    assert(b.allows(tg, at(120_000)))
  }

  it should "treat a permanent outcome as a working channel: it closes an open breaker" in {
    val b = Breakers(threshold = 1, openFor = 1.minute)
    b.record(tg, Transient("reset", None), at(0))
    assert(b.record(tg, Permanent("blocked"), at(60_000)).contains(BreakerChange.Closed(tg)))
  }

  it should "keep each channel apart, and each user's webhook" in {
    val b = Breakers(threshold = 1, openFor = 1.minute)
    def user(name: String) = UserAlias.parse(name).fold(e => fail(e), identity)
    val anna = Service.of(ChannelKind.Webhook, user("anna"))
    b.record(tg, Transient("reset", None), at(0))
    b.record(anna, Transient("reset", None), at(0))
    assert(!b.allows(Service.of(ChannelKind.Telegram, user("bob")), at(1)))
    assert(!b.allows(anna, at(1)))
    assert(b.allows(Service.of(ChannelKind.Webhook, user("bob")), at(1)))
    assert(b.allows(Service(ChannelKind.Xmpp), at(1)))
  }
