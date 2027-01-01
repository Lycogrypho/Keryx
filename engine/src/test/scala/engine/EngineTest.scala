package it.grypho.scala.keryx
package engine

import core.*
import org.scalatest.flatspec.AnyFlatSpec
import testkit.*

import java.util.concurrent.atomic.{AtomicBoolean, AtomicInteger}
import scala.concurrent.duration.*

/** F_0008: the relay service and the engine's workers and scheduler (DN7). */
class EngineTest extends AnyFlatSpec:

  private def alias(s: String): UserAlias = UserAlias.parse(s).fold(e => fail(e), identity)

  private val owner = User(alias("owner"), List(ChannelIdentity(ChannelKind.Telegram, "1001")))
  private val agent = User(alias("agent"), List(ChannelIdentity(ChannelKind.Mcp, "agent")))
  private val directory = StaticDirectory(Seq(owner, agent))
  private val access = AccessPolicy.build(directory.users.map(_.alias), Map.empty, List(AccessEntry.Everyone))
    .fold(es => fail(es.mkString), identity)
  private val router = Router(directory, access)

  "the relay" should "store an accepted message for its recipient and submit it" in {
    val store = MemoryStore()
    var submitted = List.empty[DeliveryId]
    val relay = EngineRelay(router, store, d => { submitted ::= d; true }, CountingIds(), ManualClock())
    val sent = relay.send(agent.alias, ChannelKind.Mcp, "owner", None, "hi")
    assert(sent == Right(CountingIds.id(1)))
    assert(store.all.map(r => (r.recipient, r.state, r.envelope.body.asText)) == Seq((owner.alias, DeliveryState.Accepted, "hi")))
    assert(submitted == store.all.map(_.id).toList)
  }

  it should "refuse an unknown recipient with the uniform error, storing nothing" in {
    val store = MemoryStore()
    val relay = EngineRelay(router, store, _ => true, CountingIds(), ManualClock())
    assert(relay.send(agent.alias, ChannelKind.Mcp, "ghost", None, "hi") == Left(RouteError.UnknownRecipientText))
    assert(store.all.isEmpty)
  }

  it should "defer a message the queue cannot take, so the scheduler picks it up" in {
    val store = MemoryStore()
    val clock = ManualClock()
    val relay = EngineRelay(router, store, _ => false, CountingIds(), clock)
    relay.send(agent.alias, ChannelKind.Mcp, "owner", None, "hi")
    assert(store.all.map(_.state) == Seq(DeliveryState.Deferred(clock.now())))
  }

  it should "give a sender its recipients, and a pull user its mailbox" in {
    val store = MemoryStore()
    val relay = EngineRelay(router, store, _ => true, CountingIds(), ManualClock())
    assert(relay.recipients(agent.alias) == Seq(agent.alias, owner.alias))
    relay.send(owner.alias, ChannelKind.Telegram, "agent", None, "hi")
    store.all.foreach(r => store.update(r.id, DeliveryState.Stored(ChannelKind.Mcp)))
    assert(relay.mailbox(agent.alias, ChannelKind.Mcp, 10).map(_.body.asText) == Seq("hi"))
    assert(relay.acknowledge(agent.alias, ChannelKind.Mcp, Seq(CountingIds.id(1))) == 1)
  }

  "a message to a group" should "be one message with a delivery per other member, all stored before any is submitted" in {
    val phone  = User(alias("phone"), List(ChannelIdentity(ChannelKind.Telegram, "2002")))
    val team   = Group(alias("team"), Seq(agent.alias, owner.alias, phone.alias))
    val users  = StaticDirectory(Seq(owner, agent, phone), Seq(team))
    val policy = AccessPolicy.build(users.users.map(_.alias), Map.empty, List(AccessEntry.Everyone), users.groups)
      .fold(es => fail(es.mkString), identity)
    val store  = MemoryStore()
    var storedAtSubmit = List.empty[Int]
    val relay  = EngineRelay(Router(users, policy), store, _ => { storedAtSubmit ::= store.all.size; true }, CountingIds(),
                             ManualClock())
    assert(relay.send(agent.alias, ChannelKind.Mcp, "Team", None, "hi") == Right(CountingIds.id(1)))
    assert(store.all.map(_.recipient) == Seq(owner.alias, phone.alias))
    assert(store.all.map(_.envelope.id).distinct == Seq(CountingIds.id(1)))
    assert(store.all.map(_.envelope.to).distinct == Seq(team.name))
    assert(storedAtSubmit == List(2, 2))
    assert(relay.groups(agent.alias) == Seq(team.name))
  }

  "a reply" should "keep the reference to a message its sender received" in {
    val store = MemoryStore()
    val relay = EngineRelay(router, store, _ => true, CountingIds(), ManualClock())
    relay.send(owner.alias, ChannelKind.Telegram, "agent", None, "question?")
    val answer = relay.send(agent.alias, ChannelKind.Mcp, "owner", None, "answer", Some(CountingIds.id(1)))
    assert(answer == Right(CountingIds.id(2)))
    assert(store.all.last.envelope.inReplyTo.contains(CountingIds.id(1)))
  }

  it should "be refused, storing nothing, when its sender never received the message" in {
    val store = MemoryStore()
    val relay = EngineRelay(router, store, _ => true, CountingIds(), ManualClock())
    relay.send(owner.alias, ChannelKind.Telegram, "agent", None, "question?")
    assert(relay.send(owner.alias, ChannelKind.Telegram, "agent", None, "x", Some(CountingIds.id(1))) ==
      Left(EngineRelay.UnknownOriginal))
    assert(store.all.size == 1)
  }

  "a channel's message ID" should "lead the recipient to the original" in {
    val store = MemoryStore()
    val relay = EngineRelay(router, store, _ => true, CountingIds(), ManualClock())
    relay.send(agent.alias, ChannelKind.Mcp, "owner", None, "hi")
    store.recordAttempt(store.all.head.id,
                        Attempt(ChannelKind.Telegram, 1, ManualClock().now(), DeliveryOutcome.Sent(Some("77"))))
    assert(relay.original(owner.alias, ChannelKind.Telegram, "77").contains(Original(CountingIds.id(1), agent.alias)))
    assert(relay.original(agent.alias, ChannelKind.Telegram, "77").isEmpty)
  }

  /** How long to wait before calling the engine stuck: far beyond a cold start on a busy machine. */
  private val Patience = 30.seconds

  /** Waits for a condition the engine's threads make true. */
  private def eventually(condition: => Boolean): Unit =
    val deadline = System.nanoTime() + Patience.toNanos
    while !condition && System.nanoTime() < deadline do Thread.sleep(10)
    assert(condition)

  private final class Running(store: MessageStore, retention: Option[FiniteDuration] = None):
    val clock     = ManualClock()
    val telegram  = ScriptedAdapter(ChannelKind.Telegram)
    val settings  = EngineSettings(workers = 2, tick = 20.millis)
    val deliverer = Deliverer(store, directory, Map(ChannelKind.Telegram -> telegram), clock, CountingIds(), settings,
                              Breakers(5, 1.minute), clock.sleep)
    val engine    = Engine(deliverer, store, clock, settings, retention)
    private var thread = Option.empty[Thread]

    def start(): this.type =
      thread = Some(Thread.ofVirtual().start(() => engine.run()))
      this

    def stop(): Unit =
      engine.stop()
      thread.foreach { t =>
        t.join(Patience.toMillis)
        assert(!t.isAlive, "run() did not return after stop()")
      }

  private def accepted(store: MemoryStore, n: Int): DeliveryId =
    store.accept(Envelope(CountingIds.id(n), agent.alias, ChannelKind.Mcp, owner.alias, None, MessageKind.Message,
                          Body.text("hi"), None, Timestamp.ofEpochMilli(0)), owner.alias)

  "the engine" should "deliver a submitted delivery" in {
    val store = MemoryStore()
    val r = Running(store).start()
    try
      val d = accepted(store, 1)
      assert(r.engine.submit(d))
      eventually(store.delivery(d).exists(_.state == DeliveryState.Delivered(ChannelKind.Telegram)))
    finally r.stop()
  }

  it should "resume pending deliveries at start" in {
    val store = MemoryStore()
    val d = accepted(store, 1)
    store.update(d, DeliveryState.Attempting(ChannelKind.Telegram, 1))
    val r = Running(store).start()
    try eventually(store.delivery(d).exists(_.state == DeliveryState.Delivered(ChannelKind.Telegram)))
    finally r.stop()
  }

  it should "pick up a deferred delivery when it is due" in {
    val store = MemoryStore()
    val r = Running(store).start()
    try
      val d = accepted(store, 1)
      store.update(d, DeliveryState.Deferred(r.clock.now()))
      eventually(store.delivery(d).exists(_.state == DeliveryState.Delivered(ChannelKind.Telegram)))
    finally r.stop()
  }

  it should "defer a delivery whose handling fails, tell the sender, and deliver it in the next round (F_0047)" in {
    val memory   = MemoryStore()
    val failures = AtomicInteger(1)
    val r = Running(FaultyStore(memory, (method, _) => method == "update" && failures.getAndDecrement() > 0)).start()
    try
      val start = r.clock.now()
      val d     = accepted(memory, 100)
      assert(r.engine.submit(d))
      eventually(memory.mailbox(agent.alias, ChannelKind.Mcp, 10).exists(_.body.asText.startsWith("#0064 not delivered yet to owner")))
      assert(memory.delivery(d).map(x => (x.state, x.deadline)).contains(
        (DeliveryState.Deferred(start + r.settings.retryInterval), Some(start + r.settings.retryTtl))))
      r.clock.advance(r.settings.retryInterval)
      eventually(memory.delivery(d).exists(_.state == DeliveryState.Delivered(ChannelKind.Telegram)))
    finally r.stop()
  }

  it should "come back to a delivery when the store works again (F_0047)" in {
    val memory = MemoryStore()
    val down   = AtomicBoolean(true)
    val failed = AtomicInteger(0)
    val r = Running(FaultyStore(memory, (_, _) => down.get && failed.incrementAndGet() > 0)).start()
    try
      val d = accepted(memory, 100)
      assert(r.engine.submit(d))
      eventually(failed.get >= 1)
      down.set(false)
      // The engine notes the time of the failure a moment after it, so the clock moves until it is reached.
      eventually {
        r.clock.advance(1.minute)
        memory.delivery(d).exists(_.state == DeliveryState.Delivered(ChannelKind.Telegram))
      }
    finally r.stop()
  }

  it should "leave a deferred delivery that cannot be read alone until the retry interval has passed (F_0057)" in {
    val memory = MemoryStore()
    val reads  = AtomicInteger(0)
    val r      = Running(FaultyStore(memory, (method, _) => method == "delivery" && reads.incrementAndGet() > 0))
    memory.update(accepted(memory, 100), DeliveryState.Deferred(r.clock.now()))
    r.start()
    try
      eventually(reads.get >= 2) // the handling, then the attempt to defer it
      Thread.sleep(400)          // twenty ticks
      assert(reads.get <= 4, "at most one more try, if a tick met the first one ending")
      val before = reads.get
      r.clock.advance(r.settings.retryInterval)
      eventually(reads.get > before)
    finally r.stop()
  }

  it should "delete old messages at start and every hour, all of them, even after a failure (F_0040)" in {
    val store    = MemoryStore()
    val failures = AtomicInteger(1)
    def finished(n: Int): Unit = store.update(accepted(store, n), DeliveryState.Failed("blocked")) // received at 0
    for n <- 1 to Engine.PurgeBatch + 1 do finished(n)
    val faulty = new MessageStore:
      export store.{purge as _, all as _, *}
      def purge(before: Timestamp, max: Int): Int =
        if failures.getAndDecrement() > 0 then throw IllegalStateException("purge failed, as the test asked")
        store.purge(before, max)
    val r = Running(faulty, retention = Some(10.minutes)) // the clock starts at about 17 minutes
    r.start()
    try
      eventually(failures.get <= 0)
      r.clock.advance(1.hour)
      eventually(store.all.isEmpty)
      finished(1)
      Thread.sleep(200) // ten ticks
      assert(store.all.size == 1, "purged before an hour had passed")
      r.clock.advance(1.hour)
      eventually(store.all.isEmpty)
    finally r.stop()
  }

  it should "keep every message when it has no retention (F_0040)" in {
    val store = MemoryStore()
    store.update(accepted(store, 1), DeliveryState.Failed("blocked"))
    val r = Running(store).start()
    try
      r.clock.advance(1000.days)
      Thread.sleep(200) // ten ticks
      assert(store.all.size == 1)
    finally r.stop()
  }

  it should "queue a delivery once, however often it is submitted" in {
    val store = MemoryStore()
    val r = Running(store)
    val d = accepted(store, 1)
    assert(r.engine.submit(d))
    assert(r.engine.submit(d))
    r.start()
    try
      eventually(store.delivery(d).exists(_.state.isFinal))
      Thread.sleep(100)
      assert(r.telegram.sent.size == 1)
    finally r.stop()
  }

  it should "refuse a delivery when its queue is full" in {
    val store = MemoryStore()
    val r = Running(store)
    val full = Engine(r.deliverer, store, r.clock, r.settings.copy(queueCapacity = 1))
    assert(full.submit(accepted(store, 1)))
    assert(!full.submit(accepted(store, 2)))
  }
