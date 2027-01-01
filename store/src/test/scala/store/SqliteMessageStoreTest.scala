package it.grypho.scala.keryx
package store

import core.*
import org.scalatest.BeforeAndAfter
import org.scalatest.flatspec.AnyFlatSpec

import java.nio.file.{Files, Path}
import scala.concurrent.duration.*

/** F_0007: the SQLite message store (DN12). */
class SqliteMessageStoreTest extends AnyFlatSpec with BeforeAndAfter:

  private var dir: Option[Path] = None
  private def dbFile: Path = dir.getOrElse(fail("no directory")).resolve("keryx.db")

  before { dir = Some(Files.createTempDirectory("keryx-store")) }
  after {
    dir.foreach { d =>
      Files.list(d).forEach(f => Files.deleteIfExists(f))
      Files.deleteIfExists(d)
    }
    dir = None
  }

  private def withStore[A](f: SqliteMessageStore => A): A =
    val store = SqliteMessageStore.open(dbFile)
    try f(store) finally store.close()

  private def alias(s: String): UserAlias = UserAlias.parse(s).fold(e => fail(e), identity)
  private def id(n: Int): MessageId = MessageId.fromBytes(IArray.fill[Byte](16)(n.toByte))
  private def at(ms: Long): Timestamp = Timestamp.ofEpochMilli(ms)

  private val owner = alias("owner")
  private val agent = alias("agent")

  private def envelope(n: Int, to: UserAlias = agent, text: String = "hello", received: Long = 1000): Envelope =
    Envelope(id(n), owner, ChannelKind.Telegram, to, None, MessageKind.Message, Body.text(text), None, at(received))

  "opening a store" should "create the schema once, and not re-apply it on reopen" in {
    withStore(s => assert(s.schemaVersion == 5))
    withStore(s => assert(s.schemaVersion == 5))
  }

  it should "upgrade a version 1 database, keeping its messages" in {
    val sql = String(getClass.getResourceAsStream("/it/grypho/scala/keryx/store/migrations/001.sql").readAllBytes(), "UTF-8")
    val v1  = sql.linesIterator.filterNot(_.startsWith("--")).mkString("\n").split(';').map(_.trim).filter(_.nonEmpty)
    val rows = Seq("CREATE TABLE schema_version (version INTEGER NOT NULL)", "INSERT INTO schema_version VALUES (1)",
      s"INSERT INTO message VALUES ('${id(1).value}', 1000, 'owner', 'telegram', 'agent', NULL, 'message', x'6869', NULL, NULL)",
      s"INSERT INTO delivery (message_id, recipient, state) VALUES ('${id(1).value}', 'agent', 'stored')")
    val conn = org.sqlite.JDBC.createConnection(s"jdbc:sqlite:$dbFile", java.util.Properties())
    try
      val st = conn.createStatement()
      (v1.toSeq ++ rows).foreach(st.executeUpdate)
    finally conn.close()
    withStore { s =>
      assert(s.schemaVersion == 5)
      assert(s.mailbox(agent, ChannelKind.Mcp, 10).map(i => (i.body.asText, i.inReplyTo)) == Seq(("hi", None)))
      assert(s.received(agent, id(1)))
    }
  }

  it should "refuse a database of a newer Keryx, naming both versions and changing nothing (F_0050)" in {
    def raw[A](f: java.sql.Statement => A): A =
      val conn = org.sqlite.JDBC.createConnection(s"jdbc:sqlite:$dbFile", java.util.Properties())
      try f(conn.createStatement()) finally conn.close()
    withStore(_.accept(envelope(1), agent))
    raw(_.executeUpdate("INSERT INTO schema_version VALUES (99)"))
    val refused = intercept[IllegalStateException](withStore(_ => ()))
    assert(refused.getMessage.contains("version 99") && refused.getMessage.contains("up to 5"), refused.getMessage)
    assert(raw { st =>
      val rs = st.executeQuery("SELECT COUNT(*), MAX(version) FROM schema_version")
      (rs.getInt(1), rs.getInt(2))
    } == (6, 99))
  }

  it should "turn on write-ahead logging" in {
    withStore(s => assert(s.journalMode.equalsIgnoreCase("wal")))
  }

  "an accepted message" should "round-trip with every field" in {
    val e = Envelope(id(1), owner, ChannelKind.Mcp, agent, Some(ChannelKind.Telegram), MessageKind.Status,
                     Body.text("κῆρυξ"), Some(Signature("key-1", "c2ln")), at(1234),
                     inReplyTo = Some(id(9)))
    withStore { s =>
      val d = s.accept(e, agent)
      assert(s.delivery(d).contains(DeliveryRecord(d, e, agent, DeliveryState.Accepted, None, Nil)))
    }
  }

  it should "start in the state it is given (F_0047)" in {
    withStore { s =>
      val d = s.accept(envelope(5), agent, DeliveryState.Stored(ChannelKind.Mcp))
      assert(s.delivery(d).map(_.state).contains(DeliveryState.Stored(ChannelKind.Mcp)))
      assert(s.mailbox(agent, ChannelKind.Mcp, 10).map(_.id) == Seq(envelope(5).id))
    }
  }

  it should "survive reopening the store" in {
    val d = withStore(_.accept(envelope(2), agent))
    withStore(s => assert(s.delivery(d).map(_.envelope).contains(envelope(2))))
  }

  "every delivery state" should "round-trip, with the deadline" in {
    val states = Seq(DeliveryState.Accepted, DeliveryState.Attempting(ChannelKind.Telegram, 3),
                     DeliveryState.Deferred(at(5000)), DeliveryState.Delivered(ChannelKind.Telegram),
                     DeliveryState.Stored(ChannelKind.Mcp), DeliveryState.Failed("no channel left"))
    withStore { s =>
      for (state, n) <- states.zipWithIndex do
        val d = s.accept(envelope(10 + n), agent)
        s.update(d, state, Some(at(9000 + n)))
        assert(s.delivery(d).map(r => (r.state, r.deadline)).contains((state, Some(at(9000 + n)))), state)
    }
  }

  "an update without a deadline" should "keep the stored one" in {
    withStore { s =>
      val d = s.accept(envelope(3), agent)
      s.update(d, DeliveryState.Deferred(at(10)), Some(at(99)))
      s.update(d, DeliveryState.Attempting(ChannelKind.Telegram, 1))
      assert(s.delivery(d).flatMap(_.deadline).contains(at(99)))
    }
  }

  "every attempt outcome" should "round-trip, in the order recorded" in {
    val outcomes = Seq(DeliveryOutcome.Sent(), DeliveryOutcome.Sent(Some("77")), DeliveryOutcome.Transient("429", Some(30.seconds)),
                       DeliveryOutcome.Transient("reset", None), DeliveryOutcome.Permanent("403 blocked"),
                       DeliveryOutcome.Ambiguous("timeout after send"))
    val attempts = outcomes.zipWithIndex.map((o, n) => Attempt(ChannelKind.Telegram, n + 1, at(100 + n), o, part = n + 2)).toList
    withStore { s =>
      val d = s.accept(envelope(4), agent)
      attempts.foreach(s.recordAttempt(d, _))
      assert(s.delivery(d).map(_.attempts).contains(attempts))
    }
  }

  "unfinished" should "list the accepted and attempting deliveries, and due the deferred ones whose time has come" in {
    withStore { s =>
      val accepted   = s.accept(envelope(20), agent)
      val attempting = s.accept(envelope(21), agent)
      val early      = s.accept(envelope(22), agent)
      val late       = s.accept(envelope(23), agent)
      val done       = s.accept(envelope(24), agent)
      s.update(attempting, DeliveryState.Attempting(ChannelKind.Telegram, 1))
      s.update(early, DeliveryState.Deferred(at(500)))
      s.update(late, DeliveryState.Deferred(at(1500)))
      s.update(done, DeliveryState.Delivered(ChannelKind.Telegram))
      assert(s.unfinished() == Seq(accepted, attempting))
      assert(s.due(at(1000)) == Seq(early))
      assert(s.due(at(1500)) == Seq(early, late))
    }
  }

  "a delivery that cannot be read" should "not hide the others that are due (F_0052)" in {
    withStore { s =>
      val bad  = s.accept(envelope(25), agent, DeliveryState.Deferred(at(500)))
      val good = s.accept(envelope(26), agent, DeliveryState.Deferred(at(600)))
      val conn = org.sqlite.JDBC.createConnection(s"jdbc:sqlite:$dbFile", java.util.Properties())
      try conn.createStatement().executeUpdate(s"UPDATE message SET origin = 'pigeon' WHERE id = '${id(25).value}'")
      finally conn.close()
      assert(s.due(at(1000)) == Seq(bad, good))
      intercept[IllegalStateException](s.delivery(bad))
      assert(s.delivery(good).isDefined)
    }
  }

  "a mailbox" should "hold only its owner's stored, unacknowledged items, oldest first, at most max" in {
    withStore { s =>
      val second = s.accept(envelope(31, received = 2000), agent)
      val first  = s.accept(envelope(30, received = 1000), agent)
      val third  = s.accept(envelope(32, received = 3000), agent)
      val other  = s.accept(envelope(33, to = owner), owner)
      val notYet = s.accept(envelope(34), agent)
      Seq(first, second, third, other).foreach(s.update(_, DeliveryState.Stored(ChannelKind.Mcp)))
      assert(s.mailbox(agent, ChannelKind.Mcp, 10).map(_.id) == Seq(id(30), id(31), id(32)))
      assert(s.mailbox(agent, ChannelKind.Mcp, 2).map(_.id) == Seq(id(30), id(31)))
      val item = s.mailbox(agent, ChannelKind.Mcp, 1).head
      assert(item == MailboxItem(id(30), owner, false, ChannelKind.Telegram, at(1000), MessageKind.Message, Body.text("hello")))
      assert(s.mailbox(owner, ChannelKind.Mcp, 10).map(_.id) == Seq(id(33)))
      assert(notYet.value > 0)
    }
  }

  it should "be one per channel, each with its own items, usage and acknowledgements (F_0038)" in {
    withStore { s =>
      s.update(s.accept(envelope(35), agent), DeliveryState.Stored(ChannelKind.Mcp))
      s.update(s.accept(envelope(36), agent), DeliveryState.Stored(ChannelKind.Api))
      assert(s.mailbox(agent, ChannelKind.Mcp, 10).map(_.id) == Seq(id(35)))
      assert(s.mailbox(agent, ChannelKind.Api, 10).map(_.id) == Seq(id(36)))
      assert(s.acknowledge(agent, ChannelKind.Api, Seq(id(35), id(36))) == 1)
      assert(s.mailboxUsage(agent, ChannelKind.Api).items == 0)
      assert(s.mailboxUsage(agent, ChannelKind.Mcp).items == 1)
    }
  }

  "acknowledging" should "remove the owner's items only, and count them" in {
    withStore { s =>
      val mine   = s.accept(envelope(40), agent)
      val theirs = s.accept(envelope(41, to = owner), owner)
      Seq(mine, theirs).foreach(s.update(_, DeliveryState.Stored(ChannelKind.Mcp)))
      assert(s.acknowledge(agent, ChannelKind.Mcp, Seq(id(40), id(41), id(99))) == 1)
      assert(s.mailbox(agent, ChannelKind.Mcp, 10).isEmpty)
      assert(s.mailbox(owner, ChannelKind.Mcp, 10).map(_.id) == Seq(id(41)))
      assert(s.acknowledge(agent, ChannelKind.Mcp, Seq(id(40))) == 0)
    }
  }

  "the usage of a mailbox" should "count its unacknowledged items and their bytes" in {
    withStore { s =>
      val a = s.accept(envelope(50, text = "abc"), agent)
      val b = s.accept(envelope(51, text = "κῆ"), agent)
      Seq(a, b).foreach(s.update(_, DeliveryState.Stored(ChannelKind.Mcp)))
      assert(s.mailboxUsage(agent, ChannelKind.Mcp) == MailboxUsage(2, 3 + "κῆ".getBytes("UTF-8").length))
      s.acknowledge(agent, ChannelKind.Mcp, Seq(id(50)))
      assert(s.mailboxUsage(agent, ChannelKind.Mcp) == MailboxUsage(1, "κῆ".getBytes("UTF-8").length))
      assert(s.mailboxUsage(owner, ChannelKind.Mcp) == MailboxUsage(0, 0))
    }
  }

  it should "say which message an item answers" in {
    withStore { s =>
      s.update(s.accept(envelope(52).copy(inReplyTo = Some(id(51))), agent), DeliveryState.Stored(ChannelKind.Mcp))
      assert(s.mailbox(agent, ChannelKind.Mcp, 1).map(_.inReplyTo) == Seq(Some(id(51))))
    }
  }

  "a channel's message ID" should "lead its recipient, and nobody else, to the message and its sender" in {
    withStore { s =>
      val d = s.accept(envelope(70), agent)
      s.recordAttempt(d, Attempt(ChannelKind.Telegram, 1, at(1), DeliveryOutcome.Ambiguous("77")))
      assert(s.deliveredAs(agent, ChannelKind.Telegram, "77").isEmpty)
      s.recordAttempt(d, Attempt(ChannelKind.Telegram, 2, at(2), DeliveryOutcome.Sent(Some("77"))))
      assert(s.deliveredAs(agent, ChannelKind.Telegram, "77").contains(Original(id(70), owner)))
      assert(s.deliveredAs(agent, ChannelKind.Telegram, "78").isEmpty)
      assert(s.deliveredAs(agent, ChannelKind.Mcp, "77").isEmpty)
      assert(s.deliveredAs(owner, ChannelKind.Telegram, "77").isEmpty)
    }
  }

  it should "lead nowhere for a status" in {
    withStore { s =>
      val d = s.accept(envelope(71).copy(kind = MessageKind.Status), agent)
      s.recordAttempt(d, Attempt(ChannelKind.Telegram, 1, at(1), DeliveryOutcome.Sent(Some("77"))))
      assert(s.deliveredAs(agent, ChannelKind.Telegram, "77").isEmpty)
      assert(!s.received(agent, id(71)))
    }
  }

  "a received message" should "be known to its recipient only, also once acknowledged" in {
    withStore { s =>
      s.update(s.accept(envelope(72), agent), DeliveryState.Stored(ChannelKind.Mcp))
      s.acknowledge(agent, ChannelKind.Mcp, Seq(id(72)))
      assert(s.received(agent, id(72)))
      assert(!s.received(owner, id(72)))
      assert(!s.received(agent, id(73)))
    }
  }

  "a message to several recipients" should "be stored for all of them, or for none (F_0058)" in {
    withStore { s =>
      assert(s.acceptAll(envelope(63), Seq(agent, owner)).flatMap(s.delivery).map(_.recipient) == Seq(agent, owner))
      val conn = org.sqlite.JDBC.createConnection(s"jdbc:sqlite:$dbFile", java.util.Properties())
      try conn.createStatement().executeUpdate("CREATE TRIGGER refuse BEFORE INSERT ON delivery WHEN NEW.recipient = 'owner' " +
        "BEGIN SELECT RAISE(ABORT, 'refused, as the test asked'); END")
      finally conn.close()
      intercept[java.sql.SQLException](s.acceptAll(envelope(64), Seq(agent, owner)))
      assert(s.deliveriesOf(id(64)).isEmpty)
      assert(s.unfinished().size == 2)
    }
  }

  "a purge" should "delete old messages that are finished with, and nothing else (F_0040)" in {
    val stored = DeliveryState.Stored(ChannelKind.Mcp)
    withStore { s =>
      def message(n: Int, received: Long, states: DeliveryState*): Unit =
        val ds = s.acceptAll(envelope(n, received = received), Seq(agent, owner).take(states.size))
        ds.zip(states).foreach { (d, state) =>
          s.recordAttempt(d, Attempt(ChannelKind.Telegram, 1, at(received), DeliveryOutcome.Sent(Some(n.toString))))
          s.update(d, state)
        }
      message(80, 10, DeliveryState.Delivered(ChannelKind.Telegram))
      message(81, 10, DeliveryState.Failed("blocked"))
      message(82, 10, stored)
      s.acknowledge(agent, ChannelKind.Mcp, Seq(id(82)))
      val finished = Seq(80, 81, 82)
      message(83, 10, stored) // never read
      message(84, 10, DeliveryState.Deferred(at(99)))
      message(85, 10, DeliveryState.Accepted)
      message(86, 10, DeliveryState.Attempting(ChannelKind.Telegram, 1))
      message(87, 10, DeliveryState.Delivered(ChannelKind.Telegram), stored) // one member has not read it
      message(88, 20, DeliveryState.Delivered(ChannelKind.Telegram)) // not old enough
      assert(s.purge(at(20), 2) == 2)
      assert(s.purge(at(20), 10) == 1)
      assert(s.purge(at(20), 10) == 0)
      finished.foreach(n => assert(s.deliveriesOf(id(n)).isEmpty && !s.received(agent, id(n)), n))
      assert(s.deliveredAs(agent, ChannelKind.Telegram, "80").isEmpty)
      for n <- 83 to 88 do assert(s.deliveriesOf(id(n)).forall(_.attempts.size == 1) && s.received(agent, id(n)), n)
      assert(s.mailbox(agent, ChannelKind.Mcp, 10).map(_.id) == Seq(id(83)))
    }
  }

  it should "leave nothing of a deleted message in the file" in {
    val secret = "a text nobody should find again"
    def inFile = String(Files.readAllBytes(dbFile), "ISO-8859-1").contains(secret)
    withStore(s => s.update(s.accept(envelope(89, text = secret), agent), DeliveryState.Failed("blocked")))
    assert(inFile)
    withStore(_.purge(at(2000), 10))
    assert(!inFile)
  }

  "one message to two recipients" should "be stored once, with two deliveries" in {
    withStore { s =>
      val e  = envelope(60)
      val d1 = s.accept(e, agent)
      val d2 = s.accept(e, owner)
      assert(d1 != d2)
      assert(s.delivery(d2).map(_.recipient).contains(owner))
      s.accept(envelope(61), agent)
      s.update(d2, DeliveryState.Stored(ChannelKind.Mcp))
      assert(s.deliveriesOf(e.id).map(r => (r.id, r.recipient, r.state)) ==
        Seq((d1, agent, DeliveryState.Accepted), (d2, owner, DeliveryState.Stored(ChannelKind.Mcp))))
      assert(s.deliveriesOf(id(62)).isEmpty)
    }
  }
