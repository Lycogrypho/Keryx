package it.grypho.scala.keryx
package engine

import core.*
import core.DeliveryOutcome.*
import org.scalatest.flatspec.AnyFlatSpec
import testkit.*

import scala.concurrent.duration.*

/** F_0016: the admin hears when a channel stops working and when it works again (DN7). */
class OutageNoticesTest extends AnyFlatSpec:

  private def alias(s: String): UserAlias = UserAlias.parse(s).fold(e => fail(e), identity)

  private val adminTg   = ChannelIdentity(ChannelKind.Telegram, "1001")
  private val adminXmpp = ChannelIdentity(ChannelKind.Xmpp, "admin@example.org")
  private val phone     = User(alias("phone"), List(ChannelIdentity(ChannelKind.Telegram, "2002")))
  private val agent     = User(alias("agent"), List(ChannelIdentity(ChannelKind.Mcp, "agent")))

  private val down = Transient("connection refused", None)

  /** One failure opens a breaker for a minute; the admin hears of a channel at most every 15 minutes. */
  private val settings = EngineSettings(attemptsPerChannel = 1, retryTtl = 1.hour, noticeInterval = 15.minutes)

  private final class Fixture(adminChannels: ChannelIdentity*)(telegram: DeliveryOutcome*)(xmpp: DeliveryOutcome*):
    val clock     = ManualClock()
    val store     = MemoryStore()
    val ids       = CountingIds()
    val tg        = ScriptedAdapter(ChannelKind.Telegram, telegram*)
    val xm        = ScriptedAdapter(ChannelKind.Xmpp, xmpp*)
    val breakers  = Breakers(threshold = 1, openFor = 1.minute)
    val admin     = User(alias("admin"), adminChannels.toList)
    val notices   = OutageNotices(admin, store, ids, breakers, settings.noticeInterval)
    val deliverer = Deliverer(store, StaticDirectory(Seq(admin, phone, agent)), Map(tg.kind -> tg, xm.kind -> xm), clock,
                              ids, settings, breakers, clock.sleep, Some(notices))

    /** Sends a message to the phone, over Telegram. */
    def toPhone(): Unit =
      deliverer.process(store.accept(Envelope(ids.next(), agent.alias, ChannelKind.Mcp, phone.alias, None,
                                              MessageKind.Message, Body.text("hello"), None, clock.now()), phone.alias))

    /** What the scheduler does at a tick, for the notices only. */
    def tick(): Unit =
      store.due(clock.now()).filter(store.delivery(_).exists(_.recipient == admin.alias)).foreach(deliverer.process)

    /** Every notice made, delivered or not. */
    def made: Seq[DeliveryRecord] = store.all.filter(_.recipient == admin.alias)
    def texts: Seq[String]        = made.map(_.envelope.body.asText)

  "an outage" should "be told to the admin on another channel, and so its end" in {
    val f     = Fixture(adminTg, adminXmpp)(down, Sent())()
    val start = Render.time(f.clock.now())
    f.toPhone()
    f.tick()
    assert(f.xm.sent.toSeq == Seq(adminXmpp -> s"keryx: telegram is not working as of $start: connection refused"))
    f.clock.advance(1.minute)
    val end = Render.time(f.clock.now())
    f.toPhone()
    f.tick()
    assert(f.xm.sent.drop(1).toSeq == Seq(adminXmpp -> s"keryx: telegram works again as of $end"))
    assert(f.tg.sent.map(_._1).forall(_ != adminTg), "a notice went over the channel it is about")
  }

  it should "reach a mailbox as a status" in {
    val f = Fixture(ChannelIdentity(ChannelKind.Mcp, "admin"))(down)()
    f.toPhone()
    f.tick()
    val items = f.store.mailbox(f.admin.alias, ChannelKind.Mcp, 10)
    assert(items.map(i => (i.kind, i.channel)) == Seq((MessageKind.Status, ChannelKind.Telegram)))
    assert(items.head.body.asText.startsWith("telegram is not working as of "))
  }

  it should "never go over the channel it is about, even when that channel works again first" in {
    val f = Fixture(adminTg, adminXmpp)(down)(Permanent("not allowed"))
    f.toPhone()
    f.tick()
    assert(f.made.map(_.state).forall(_.isInstanceOf[DeliveryState.Deferred]), f.made)
    f.clock.advance(settings.retryInterval)
    f.toPhone() // Telegram works again
    f.tick()
    assert(f.made.map(_.state) == Seq.fill(2)(DeliveryState.Delivered(ChannelKind.Xmpp)))
    assert(f.tg.sent.map(_._1).forall(_ != adminTg))
  }

  it should "make no notice for an admin with no other channel" in {
    val f = Fixture(adminTg)(down)()
    f.toPhone()
    assert(f.made.isEmpty)
  }

  "a flapping channel" should "be told once per interval, each time with its end" in {
    val f = Fixture(adminXmpp)(down, Sent(), down, Sent())()
    for _ <- 1 to 4 do
      f.toPhone()
      f.clock.advance(1.minute)
    assert(f.texts.size == 2, f.texts)
    assert(f.texts.head.startsWith("telegram is not working"))
    assert(f.texts.last.startsWith("telegram works again"))
  }

  it should "be told as not working when the interval ends and it still fails" in {
    val f = Fixture(adminXmpp)(down, Sent(), down, down)()
    for _ <- 1 to 3 do
      f.toPhone()
      f.clock.advance(1.minute)
    assert(f.texts.size == 2, f.texts)
    f.clock.advance(12.minutes)
    f.toPhone() // a probe that fails: the breaker does not turn, yet the admin still thinks it works
    assert(f.texts.size == 3, f.texts)
    assert(f.texts.last.startsWith("telegram is not working"))
  }

  "a webhook that fails" should "be told with its user's name (F_0019)" in {
    val f    = Fixture(adminXmpp)()()
    val hook = Service.of(ChannelKind.Webhook, phone.alias)
    val now  = f.clock.now()
    f.breakers.record(hook, down, now)
    f.notices.attempted(hook, down, now)
    assert(f.texts == Seq(s"the webhook of phone is not working as of ${Render.time(now)}: connection refused"))
  }

  "two broken channels" should "each have a notice" in {
    val f = Fixture(adminXmpp, ChannelIdentity(ChannelKind.Mcp, "admin"))(down)(down)
    f.toPhone()
    f.tick() // XMPP fails on Telegram's notice, which goes on to the mailbox
    f.tick()
    assert(f.store.mailbox(f.admin.alias, ChannelKind.Mcp, 10).map(_.channel).toSet == Set(ChannelKind.Telegram, ChannelKind.Xmpp))
    assert(f.texts.size == 2, f.texts)
  }
