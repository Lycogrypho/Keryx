package it.grypho.scala.keryx
package engine

import core.*
import core.DeliveryOutcome.*
import org.scalatest.flatspec.AnyFlatSpec
import testkit.*

import java.util.concurrent.{CountDownLatch, TimeUnit}
import scala.concurrent.duration.*

/** F_0008: one delivery's walk along the recipient's channels (DN7). */
class DelivererTest extends AnyFlatSpec:

  private def alias(s: String): UserAlias = UserAlias.parse(s).fold(e => fail(e), identity)

  private val ownerTg = ChannelIdentity(ChannelKind.Telegram, "1001")
  private val owner   = User(alias("owner"), List(ownerTg, ChannelIdentity(ChannelKind.Mcp, "owner")))
  private val agent   = User(alias("agent"), List(ChannelIdentity(ChannelKind.Mcp, "agent")))
  private val phone   = User(alias("phone"), List(ChannelIdentity(ChannelKind.Telegram, "2002")))
  private val tablet  = User(alias("tablet"), List(ChannelIdentity(ChannelKind.Telegram, "3003")))
  private val script  = User(alias("script"), List(ChannelIdentity(ChannelKind.Api, "script")))
  private val sender  = User(alias("sender"), List(ChannelIdentity(ChannelKind.Mcp, "sender")), readsMailbox = false)
  private val directory = StaticDirectory(Seq(owner, agent, phone, tablet, script, sender))

  private val noTtl = EngineSettings(attemptsPerChannel = 3, backoff = 1.second, maxBackoff = 10.seconds,
                                     retryInterval = 5.minutes, retryTtl = Duration.Zero)
  private val withTtl = noTtl.copy(retryTtl = 1.hour)

  /** One scenario: a store, a clock, IDs and a Telegram adapter answering from a script. */
  private final class Fixture(outcomes: DeliveryOutcome*)(val settings: EngineSettings = noTtl,
                                                           val breakers: Breakers = Breakers(5, 1.minute)):
    val clock    = ManualClock()
    val store    = MemoryStore()
    val ids      = CountingIds()
    val telegram = ScriptedAdapter(ChannelKind.Telegram, outcomes*)
    val deliverer = Deliverer(store, directory, Map(ChannelKind.Telegram -> telegram), clock, ids, settings, breakers,
                              clock.sleep)

    def send(from: User, to: User, text: String = "hello", via: Option[ChannelKind] = None,
             kind: MessageKind = MessageKind.Message): DeliveryId =
      val origin = from.channels.head.kind
      store.accept(Envelope(ids.next(), from.alias, origin, to.alias, via, kind, Body.text(text), None, clock.now()), to.alias)

    def state(d: DeliveryId): DeliveryState = store.delivery(d).map(_.state).getOrElse(fail("no delivery"))

    def statuses(of: User): Seq[String] =
      store.mailbox(of.alias, ChannelKind.Mcp, 100).filter(_.kind == MessageKind.Status).map(_.body.asText)

  "a delivery" should "be delivered at once when the channel accepts it, and the sender told" in {
    val f = Fixture(Sent())()
    val d = f.send(agent, owner)
    f.deliverer.process(d)
    assert(f.state(d) == DeliveryState.Delivered(ChannelKind.Telegram))
    assert(f.telegram.sent.toSeq == Seq(ownerTg -> "#0001 agent: hello"))
    assert(f.statuses(agent) == Seq("#0001 delivered to owner via telegram"))
  }

  it should "leave no status to a sender whose token cannot read it (F_0072)" in {
    val f = Fixture(Permanent("blocked"))()
    val d = f.send(sender, owner)
    f.deliverer.process(d)
    assert(f.state(d) == DeliveryState.Stored(ChannelKind.Mcp))
    assert(f.statuses(sender).isEmpty)
  }

  it should "leave its status in the sender's mailbox in one step (F_0047)" in {
    val f       = Fixture()()
    val d       = f.send(agent, owner)
    val updated = scala.collection.mutable.Set.empty[DeliveryId]
    val store   = FaultyStore(f.store, (method, id) => { if method == "update" then updated += id; false })
    Deliverer(store, directory, Map(ChannelKind.Telegram -> f.telegram), f.clock, f.ids, f.settings, f.breakers,
              f.clock.sleep).process(d)
    assert(f.statuses(agent) == Seq("#0001 delivered to owner via telegram"))
    assert(updated.toSet == Set(d))
  }

  it should "show which message it answers, and keep the channel's own ID" in {
    val f = Fixture(Sent(Some("77")))()
    val d = f.store.accept(Envelope(f.ids.next(), agent.alias, ChannelKind.Mcp, owner.alias, None, MessageKind.Message,
                                    Body.text("yes"), None, f.clock.now(), Some(CountingIds.id(0xdd5f))), owner.alias)
    f.deliverer.process(d)
    assert(f.telegram.sent.toSeq == Seq(ownerTg -> "#0001 agent (re #dd5f): yes"))
    assert(f.store.deliveredAs(owner.alias, ChannelKind.Telegram, "77").contains(Original(CountingIds.id(1), agent.alias)))
  }

  it should "retry a transient failure with exponential backoff" in {
    val f = Fixture(Transient("reset", None), Transient("reset", None), Sent())()
    val d = f.send(agent, owner)
    f.deliverer.process(d)
    assert(f.state(d) == DeliveryState.Delivered(ChannelKind.Telegram))
    assert(f.clock.slept.toSeq == Seq(1.second, 2.seconds))
    assert(f.store.delivery(d).map(_.attempts.map(_.number)).contains(List(1, 2, 3)))
  }

  it should "fail over to the next channel when retries run out, and report the failed channel to a pull sender" in {
    val f = Fixture(Transient("reset", None), Transient("reset", None), Transient("reset", None))()
    val d = f.send(agent, owner)
    f.deliverer.process(d)
    assert(f.state(d) == DeliveryState.Stored(ChannelKind.Mcp))
    assert(f.telegram.sent.size == 3)
    assert(f.statuses(agent) == Seq("#0001 not delivered to owner via telegram: reset", "#0001 stored for owner via mcp"))
  }

  it should "fail over at once on a permanent failure" in {
    val f = Fixture(Permanent("403 blocked"))()
    val d = f.send(agent, owner)
    f.deliverer.process(d)
    assert(f.state(d) == DeliveryState.Stored(ChannelKind.Mcp))
    assert(f.clock.slept.isEmpty)
    assert(f.telegram.sent.size == 1)
  }

  it should "fail over at once when the channel asks to wait longer than the maximum backoff" in {
    val f = Fixture(Transient("429", Some(30.seconds)))()
    val d = f.send(agent, owner)
    f.deliverer.process(d)
    assert(f.state(d) == DeliveryState.Stored(ChannelKind.Mcp))
    assert(f.clock.slept.isEmpty)
  }

  it should "wait as long as the channel asks, within the maximum backoff" in {
    val f = Fixture(Transient("429", Some(7.seconds)), Sent())()
    f.deliverer.process(f.send(agent, owner))
    assert(f.clock.slept.toSeq == Seq(7.seconds))
  }

  it should "be stored at once for a pull recipient, without calling any adapter" in {
    val f = Fixture()()
    val d = f.send(owner, agent)
    f.deliverer.process(d)
    assert(f.state(d) == DeliveryState.Stored(ChannelKind.Mcp))
    assert(f.store.mailbox(agent.alias, ChannelKind.Mcp, 10).map(_.body.asText) == Seq("hello"))
  }

  it should "use the mailbox of each user's own pull channel, for messages and for statuses (F_0038)" in {
    val f = Fixture()(settings = noTtl.copy(mailboxMaxItems = 1))
    val d = f.send(agent, script)
    f.deliverer.process(d)
    assert(f.state(d) == DeliveryState.Stored(ChannelKind.Api))
    assert(f.store.mailbox(script.alias, ChannelKind.Api, 10).map(_.body.asText) == Seq("hello"))
    assert(f.store.mailbox(script.alias, ChannelKind.Mcp, 10).isEmpty)
    assert(f.statuses(agent) == Seq("#0001 stored for script via api"))
    f.store.acknowledge(script.alias, ChannelKind.Api, Seq(CountingIds.id(1)))
    f.deliverer.process(f.send(script, owner))
    assert(f.store.mailbox(script.alias, ChannelKind.Api, 10).map(_.body.asText) ==
      Seq("#0003 delivered to owner via telegram"))
  }

  it should "use only the channel the sender named" in {
    val f = Fixture()()
    val d = f.send(agent, owner, via = Some(ChannelKind.Mcp))
    f.deliverer.process(d)
    assert(f.state(d) == DeliveryState.Stored(ChannelKind.Mcp))
    assert(f.telegram.sent.isEmpty)
  }

  it should "skip a channel whose breaker is open" in {
    val breakers = Breakers(1, 1.minute)
    val f = Fixture()(breakers = breakers)
    breakers.record(Service(ChannelKind.Telegram), Transient("reset", None), f.clock.now())
    val d = f.send(agent, owner)
    f.deliverer.process(d)
    assert(f.state(d) == DeliveryState.Stored(ChannelKind.Mcp))
    assert(f.telegram.sent.isEmpty)
  }

  "a webhook" should "get the message's fields, and fail apart from another user's (F_0019)" in {
    val hookA = ChannelIdentity(ChannelKind.Webhook, "https://a.example/in")
    val hookB = ChannelIdentity(ChannelKind.Webhook, "https://b.example/in")
    val a     = User(alias("a"), List(hookA, ChannelIdentity(ChannelKind.Api, "a")))
    val b     = User(alias("b"), List(hookB))
    val calls = scala.collection.mutable.Buffer.empty[(ChannelIdentity, MailboxItem)]
    object hooks extends ItemAdapter:
      def kind: ChannelKind = ChannelKind.Webhook
      def send(to: ChannelIdentity, item: MailboxItem): DeliveryOutcome =
        calls += (to -> item)
        if to == hookA then Transient("HTTP 503", None) else Sent()
    val f = Fixture()(breakers = Breakers(1, 1.minute))
    val d = Deliverer(f.store, StaticDirectory(Seq(a, b, agent)), Map(hooks.kind -> hooks), f.clock, f.ids, f.settings,
                      f.breakers, f.clock.sleep)
    val (toA, toB) = (f.send(agent, a), f.send(agent, b, text = "x" * 20_000))
    d.process(toA)
    d.process(toB)
    assert(f.state(toA) == DeliveryState.Stored(ChannelKind.Api))
    assert(f.state(toB) == DeliveryState.Delivered(ChannelKind.Webhook))
    assert(calls.map(_._1).toSeq == Seq(hookA, hookB))
    assert(f.store.delivery(toB).map(_.envelope.item).contains(calls.last._2))
    assert(f.statuses(agent).last == "#0002 delivered to b via webhook")
  }

  "a full mailbox" should "refuse the item, and the sender be told when no channel is left" in {
    val f = Fixture()(settings = noTtl.copy(mailboxMaxItems = 1))
    f.deliverer.process(f.send(owner, agent, text = "first"))
    val d = f.send(owner, agent, text = "second")
    f.deliverer.process(d)
    assert(f.state(d) == DeliveryState.Failed("mailbox full"))
    assert(f.store.mailbox(agent.alias, ChannelKind.Mcp, 10).map(_.body.asText) == Seq("first"))
    assert(f.telegram.sent.last == ownerTg -> "keryx: #0002 could not be delivered to agent: mailbox full")
  }

  it should "also count bytes" in {
    val f = Fixture()(settings = noTtl.copy(mailboxMaxBytes = 5))
    val d = f.send(owner, agent, text = "too long")
    f.deliverer.process(d)
    assert(f.state(d) == DeliveryState.Failed("mailbox full"))
  }

  "a delivery with no working channel" should "fail at once when the retry TTL is zero" in {
    val f = Fixture(Permanent("403 blocked"))()
    val d = f.send(agent, phone)
    f.deliverer.process(d)
    assert(f.state(d) == DeliveryState.Failed("403 blocked"))
    assert(f.statuses(agent).last == "#0001 could not be delivered to phone: 403 blocked")
  }

  it should "be deferred within the TTL, with one notice, and delivered on a later round" in {
    val f = Fixture(Permanent("down"), Permanent("down"), Sent())(settings = withTtl)
    val d = f.send(agent, phone)
    val start = f.clock.now()
    f.deliverer.process(d)
    assert(f.state(d) == DeliveryState.Deferred(start + 5.minutes))
    assert(f.store.delivery(d).flatMap(_.deadline).contains(start + 1.hour))
    f.clock.advance(5.minutes)
    f.deliverer.process(d)
    assert(f.state(d) == DeliveryState.Deferred(start + 10.minutes))
    assert(f.store.delivery(d).flatMap(_.deadline).contains(start + 1.hour))
    f.clock.advance(5.minutes)
    f.deliverer.process(d)
    assert(f.state(d) == DeliveryState.Delivered(ChannelKind.Telegram))
    val notices = f.statuses(agent).filter(_.contains("not delivered yet"))
    assert(notices.size == 1, f.statuses(agent))
  }

  it should "report a failed channel in the first round only" in {
    val f = Fixture(Permanent("down"), Permanent("down"), Permanent("still down"), Sent())(settings = withTtl)
    val d = f.send(agent, phone)
    for _ <- 1 to 4 do
      f.deliverer.process(d)
      f.clock.advance(5.minutes)
    val until = Render.time(ManualClock().now() + 1.hour)
    assert(f.statuses(agent) == Seq("#0001 not delivered to phone via telegram: down",
                                    s"#0001 not delivered yet to phone; retrying until $until",
                                    "#0001 delivered to phone via telegram"))
  }

  it should "fail when the TTL has passed" in {
    val f = Fixture(Seq.fill(20)(Permanent("down"))*)(settings = withTtl)
    val d = f.send(agent, phone)
    f.deliverer.process(d)
    f.clock.advance(1.hour)
    f.deliverer.process(d)
    assert(f.state(d).isInstanceOf[DeliveryState.Failed])
    assert(f.statuses(agent).last.startsWith("#0001 could not be delivered to phone before "))
  }

  "feedback" should "go to a push sender's own channel, final statuses only by default" in {
    val f = Fixture(Permanent("403 blocked"))()
    f.deliverer.process(f.send(owner, phone))
    assert(f.telegram.sent.toSeq == Seq(
      ChannelIdentity(ChannelKind.Telegram, "2002") -> "#0001 owner: hello",
      ownerTg -> "keryx: #0001 could not be delivered to phone: 403 blocked"))
  }

  it should "never be given about a status, so statuses cannot loop" in {
    val f = Fixture(Permanent("403 blocked"))()
    val d = f.send(agent, phone, kind = MessageKind.Status)
    f.deliverer.process(d)
    assert(f.statuses(agent).isEmpty)
  }

  "a long message" should "go out in numbered parts, each an attempt of its own" in {
    val f = Fixture(Sent(Some("70")), Sent(Some("71")), Sent(Some("72")))()
    val d = f.send(agent, phone, text = "x" * 10_000)
    f.deliverer.process(d)
    assert(f.state(d) == DeliveryState.Delivered(ChannelKind.Telegram))
    assert(f.telegram.sent.map(_._2.take(18)).toSeq == Seq("#0001 agent (1/3):", "#0001 agent (2/3):", "#0001 agent (3/3):"))
    assert(f.store.delivery(d).map(_.attempts.map(a => (a.part, a.number))).contains(List((1, 1), (2, 1), (3, 1))))
    for ref <- Seq("70", "71", "72") do
      assert(f.store.deliveredAs(phone.alias, ChannelKind.Telegram, ref).map(_.id).contains(CountingIds.id(1)), ref)
    assert(f.statuses(agent) == Seq("#0001 delivered to phone via telegram"))
  }

  it should "retry only the part that failed" in {
    val f = Fixture(Sent(), Transient("reset", None), Sent())()
    f.deliverer.process(f.send(agent, phone, text = "x" * 5000))
    assert(f.telegram.sent.map(_._2.take(17)).toSeq == Seq("#0001 agent (1/2)", "#0001 agent (2/2)", "#0001 agent (2/2)"))
  }

  it should "go on from the part that failed when the deferred retry comes" in {
    val f = Fixture(Sent(), Permanent("down"), Sent())(settings = withTtl)
    val d = f.send(agent, phone, text = "x" * 5000)
    f.deliverer.process(d)
    assert(f.state(d).isInstanceOf[DeliveryState.Deferred])
    f.clock.advance(5.minutes)
    f.deliverer.process(d)
    assert(f.state(d) == DeliveryState.Delivered(ChannelKind.Telegram))
    assert(f.telegram.sent.map(_._2.take(17)).toSeq == Seq("#0001 agent (1/2)", "#0001 agent (2/2)", "#0001 agent (2/2)"))
  }

  it should "reach the next channel whole when a part cannot be sent" in {
    val f = Fixture(Sent(), Permanent("down"))()
    val d = f.send(agent, owner, text = "x" * 5000)
    f.deliverer.process(d)
    assert(f.state(d) == DeliveryState.Stored(ChannelKind.Mcp))
    assert(f.store.mailbox(owner.alias, ChannelKind.Mcp, 1).map(_.body.size) == Seq(5000))
  }

  it should "tell the sender when it was cut" in {
    val f = Fixture()(settings = noTtl.copy(maxParts = 2))
    f.deliverer.process(f.send(agent, phone, text = "x" * 9000))
    assert(f.statuses(agent) == Seq("#0001 delivered to phone via telegram, cut to 2 parts"))
  }

  it should "be cut to the channel's limit with an ellipsis when one part is allowed" in {
    val f = Fixture(Sent())(settings = noTtl.copy(maxParts = 1))
    f.deliverer.process(f.send(agent, phone, text = "x" * 5000))
    val text = f.telegram.sent.head._2
    assert(text.length == 4096)
    assert(text.endsWith("…"))
  }

  /** One message from the agent to the group `team`, with a delivery per member. */
  private def toTeam(f: Fixture, members: Seq[User], text: String = "hello"): Seq[DeliveryId] =
    val e = Envelope(f.ids.next(), agent.alias, ChannelKind.Mcp, alias("team"), None, MessageKind.Message,
                     Body.text(text), None, f.clock.now())
    members.map(m => f.store.accept(e, m.alias))

  "a group message" should "get one status, once every delivery is final, that counts the members and names none" in {
    val f     = Fixture(Permanent("403 blocked"), Sent())()
    val first +: rest = toTeam(f, Seq(phone, tablet, owner)): @unchecked
    f.deliverer.process(first)
    assert(f.statuses(agent).isEmpty)
    rest.foreach(f.deliverer.process)
    assert(f.statuses(agent) == Seq("#0001 delivered to 2 of 3 in team"))
    assert(f.store.mailbox(agent.alias, ChannelKind.Mcp, 10).map(_.from.value) == Seq("team"))
  }

  it should "give one notice when members' deliveries are deferred" in {
    val f  = Fixture(Permanent("down"), Permanent("down"))(settings = withTtl)
    val ds = toTeam(f, Seq(phone, tablet))
    ds.foreach(f.deliverer.process)
    assert(f.statuses(agent).size == 1, f.statuses(agent))
    assert(f.statuses(agent).head.startsWith("#0001 not delivered yet to everyone in team; retrying until "))
    f.clock.advance(5.minutes)
    ds.foreach(f.deliverer.process)
    assert(f.statuses(agent).drop(1) == Seq("#0001 delivered to 2 of 2 in team"))
  }

  it should "tell the sender when it was cut" in {
    val f = Fixture()(settings = noTtl.copy(maxParts = 2))
    toTeam(f, Seq(phone, tablet), text = "x" * 9000).foreach(f.deliverer.process)
    assert(f.statuses(agent) == Seq("#0001 delivered to 2 of 2 in team, cut to 2 parts on telegram"))
  }

  it should "get exactly one status when its deliveries end at the same time" in {
    val f    = Fixture()()
    val both = CountDownLatch(2)
    // Each delivery that ends waits here for the other to end too, so without the deliverer's lock both
    // see the group settled. With it they cannot meet, and the first goes on after a moment.
    val store = new MessageStore:
      export f.store.{update as _, *}
      def update(id: DeliveryId, state: DeliveryState, deadline: Option[Timestamp]): Unit =
        f.store.update(id, state, deadline)
        if state.isFinal then
          both.countDown()
          both.await(300, TimeUnit.MILLISECONDS)
    val deliverer = Deliverer(store, directory, Map(ChannelKind.Telegram -> f.telegram), f.clock, f.ids, noTtl, f.breakers,
                              f.clock.sleep)
    val threads = toTeam(f, Seq(phone, tablet)).map(d => Thread.ofVirtual().start(() => deliverer.process(d)))
    threads.foreach(_.join())
    assert(f.statuses(agent) == Seq("#0001 delivered to 2 of 2 in team"))
  }

  "a delivery to a user no longer configured" should "fail" in {
    val f = Fixture()()
    val ghost = User(alias("ghost"), List(ChannelIdentity(ChannelKind.Mcp, "ghost")))
    val d = f.send(agent, ghost)
    f.deliverer.process(d)
    assert(f.state(d).isInstanceOf[DeliveryState.Failed])
  }

  "a final delivery" should "not be processed again" in {
    val f = Fixture(Sent())()
    val d = f.send(agent, owner)
    f.deliverer.process(d)
    f.deliverer.process(d)
    assert(f.telegram.sent.size == 1)
  }
