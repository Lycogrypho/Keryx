package it.grypho.scala.keryx
package store

import core.*

import java.nio.file.Path
import java.sql.{Connection, PreparedStatement, ResultSet, Types}
import java.util.Properties
import java.util.concurrent.locks.ReentrantLock
import scala.concurrent.duration.*
import scala.util.Using

/** The [[core.MessageStore]] on SQLite (DN12). One connection behind a lock: every call, write or
 *  read, runs alone, which serialises the writes as a single writer thread would, with less
 *  machinery. Corrupt rows (an unknown state, a malformed ID) throw `IllegalStateException`: the
 *  database was changed outside Keryx.
 *  @param conn the connection, owned by the store */
final class SqliteMessageStore private (conn: Connection) extends MessageStore, AutoCloseable:

  private val lock = ReentrantLock()

  private def locked[A](f: => A): A =
    lock.lock()
    try f finally lock.unlock()

  private def transaction[A](f: => A): A = locked {
    conn.setAutoCommit(false)
    try
      val a = f
      conn.commit()
      a
    catch
      case e: Exception =>
        conn.rollback()
        throw e
    finally conn.setAutoCommit(true)
  }

  private def prepared[A](sql: String)(f: PreparedStatement => A): A =
    Using.resource(conn.prepareStatement(sql))(f)

  private def rows[A](st: PreparedStatement)(f: ResultSet => A): List[A] =
    Using.resource(st.executeQuery()) { rs =>
      Iterator.continually(rs.next()).takeWhile(identity).map(_ => f(rs)).toList
    }

  /** The schema version of the database. */
  def schemaVersion: Int = locked(Migrations.version(conn))

  /** SQLite's journal mode, `wal` once opened. */
  def journalMode: String = locked {
    Using.resource(conn.createStatement())(st => Using.resource(st.executeQuery("PRAGMA journal_mode"))(rs => rs.getString(1)))
  }

  def accept(envelope: Envelope, recipient: UserAlias, state: DeliveryState = DeliveryState.Accepted): DeliveryId =
    transaction(insert(envelope, recipient, state))

  def acceptAll(envelope: Envelope, recipients: Seq[UserAlias]): Seq[DeliveryId] =
    transaction(recipients.map(insert(envelope, _, DeliveryState.Accepted)))

  /** Inserts a message, unless it is there, and a delivery of it. Runs inside a transaction. */
  private def insert(envelope: Envelope, recipient: UserAlias, state: DeliveryState): DeliveryId =
    prepared("""INSERT OR IGNORE INTO message
               |(id, created, sender, origin, recipient, via, kind, body, signature_key, signature, in_reply_to)
               |VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""".stripMargin) { st =>
      st.setString(1, envelope.id.value)
      st.setLong(2, envelope.received.epochMilli)
      st.setString(3, envelope.sender.value)
      st.setString(4, envelope.origin.name)
      st.setString(5, envelope.to.value)
      setOptionalString(st, 6, envelope.via.map(_.name))
      st.setString(7, Codec.kind(envelope.kind))
      st.setBytes(8, IArray.genericWrapArray(envelope.body.bytes).toArray)
      setOptionalString(st, 9, envelope.signature.map(_.keyId))
      setOptionalString(st, 10, envelope.signature.map(_.value))
      setOptionalString(st, 11, envelope.inReplyTo.map(_.value))
      st.executeUpdate()
    }
    prepared("INSERT INTO delivery (message_id, recipient, state) VALUES (?, ?, 'accepted')") { st =>
      st.setString(1, envelope.id.value)
      st.setString(2, recipient.value)
      st.executeUpdate()
    }
    val id = prepared("SELECT last_insert_rowid()")(st => rows(st)(rs => DeliveryId(rs.getLong(1))).head)
    if state != DeliveryState.Accepted then update(id, state)
    id

  def update(id: DeliveryId, state: DeliveryState, deadline: Option[Timestamp] = None): Unit = locked {
    val s = Codec.state(state)
    prepared("""UPDATE delivery SET state = ?, channel = ?, attempt = ?, next_attempt = ?, reason = ?,
               |deadline = COALESCE(?, deadline) WHERE id = ?""".stripMargin) { st =>
      st.setString(1, s.name)
      setOptionalString(st, 2, s.channel)
      setOptionalLong(st, 3, s.attempt.map(_.toLong))
      setOptionalLong(st, 4, s.nextAttempt)
      setOptionalString(st, 5, s.reason)
      setOptionalLong(st, 6, deadline.map(_.epochMilli))
      st.setLong(7, id.value)
      st.executeUpdate()
    }
  }

  def recordAttempt(id: DeliveryId, attempt: Attempt): Unit = locked {
    val o = Codec.outcome(attempt.outcome)
    prepared("""INSERT INTO attempt (delivery_id, channel, number, at, outcome, detail, retry_after_ms, part)
               |VALUES (?, ?, ?, ?, ?, ?, ?, ?)""".stripMargin) { st =>
      st.setLong(1, id.value)
      st.setString(2, attempt.channel.name)
      st.setInt(3, attempt.number)
      st.setLong(4, attempt.at.epochMilli)
      st.setString(5, o.name)
      setOptionalString(st, 6, o.detail)
      setOptionalLong(st, 7, o.retryAfterMs)
      st.setInt(8, attempt.part)
      st.executeUpdate()
    }
  }

  private val DeliverySelect =
    """SELECT d.id, d.recipient, d.state, d.channel, d.attempt, d.next_attempt, d.reason, d.deadline,
      |m.id, m.created, m.sender, m.origin, m.recipient, m.via, m.kind, m.body, m.signature_key, m.signature,
      |m.in_reply_to
      |FROM delivery d JOIN message m ON m.id = d.message_id""".stripMargin

  private def deliveries(where: String)(bind: PreparedStatement => Unit): List[DeliveryRecord] = locked {
    val found = prepared(s"$DeliverySelect $where") { st =>
      bind(st)
      rows(st) { rs =>
        val state = Codec.state(StateRow(rs.getString(3), optionalString(rs, 4), optionalLong(rs, 5).map(_.toInt),
                                         optionalLong(rs, 6), optionalString(rs, 7)))
        DeliveryRecord(DeliveryId(rs.getLong(1)), envelopeAt(rs, 9), Codec.alias(rs.getString(2)), state,
                       optionalLong(rs, 8).map(Timestamp.ofEpochMilli), Nil)
      }
    }
    found.map(r => r.copy(attempts = attemptsOf(r.id)))
  }

  private def attemptsOf(id: DeliveryId): List[Attempt] =
    prepared("SELECT channel, number, at, outcome, detail, retry_after_ms, part FROM attempt WHERE delivery_id = ? ORDER BY rowid") { st =>
      st.setLong(1, id.value)
      rows(st) { rs =>
        Attempt(Codec.channel(rs.getString(1)), rs.getInt(2), Timestamp.ofEpochMilli(rs.getLong(3)),
                Codec.outcome(OutcomeRow(rs.getString(4), optionalString(rs, 5), optionalLong(rs, 6))), rs.getInt(7))
      }
    }

  private def envelopeAt(rs: ResultSet, first: Int): Envelope =
    val signature = for key <- optionalString(rs, first + 8); value <- optionalString(rs, first + 9) yield Signature(key, value)
    Envelope(Codec.messageId(rs.getString(first)), Codec.alias(rs.getString(first + 2)), Codec.channel(rs.getString(first + 3)),
             Codec.alias(rs.getString(first + 4)), optionalString(rs, first + 5).map(Codec.channel),
             Codec.kind(rs.getString(first + 6)), Body.bytes(IArray.unsafeFromArray(rs.getBytes(first + 7))), signature,
             Timestamp.ofEpochMilli(rs.getLong(first + 1)), optionalString(rs, first + 10).map(Codec.messageId))

  def delivery(id: DeliveryId): Option[DeliveryRecord] =
    deliveries("WHERE d.id = ?")(_.setLong(1, id.value)).headOption

  def deliveriesOf(id: MessageId): Seq[DeliveryRecord] =
    deliveries("WHERE d.message_id = ? ORDER BY d.id")(_.setString(1, id.value))

  /** The IDs alone, so a row that cannot be read stops only its own delivery (F_0052). */
  private def ids(where: String)(bind: PreparedStatement => Unit): List[DeliveryId] = locked {
    prepared(s"SELECT id FROM delivery $where") { st =>
      bind(st)
      rows(st)(rs => DeliveryId(rs.getLong(1)))
    }
  }

  def unfinished(): Seq[DeliveryId] = ids("WHERE state IN ('accepted', 'attempting') ORDER BY id")(_ => ())

  def due(now: Timestamp): Seq[DeliveryId] =
    ids("WHERE state = 'deferred' AND next_attempt <= ? ORDER BY next_attempt, id")(_.setLong(1, now.epochMilli))

  def mailbox(owner: UserAlias, channel: ChannelKind, max: Int): Seq[MailboxItem] = locked {
    prepared("""SELECT m.id, m.sender, m.origin, m.created, m.kind, m.body, m.in_reply_to
               |FROM delivery d JOIN message m ON m.id = d.message_id
               |WHERE d.recipient = ? AND d.channel = ? AND d.state = 'stored' AND d.acknowledged = 0
               |ORDER BY m.created, d.id LIMIT ?""".stripMargin) { st =>
      st.setString(1, owner.value)
      st.setString(2, channel.name)
      st.setInt(3, max)
      // `verified` is false until signatures are checked (F_0002).
      rows(st)(rs => MailboxItem(Codec.messageId(rs.getString(1)), Codec.alias(rs.getString(2)), false,
                                 Codec.channel(rs.getString(3)), Timestamp.ofEpochMilli(rs.getLong(4)),
                                 Codec.kind(rs.getString(5)), Body.bytes(IArray.unsafeFromArray(rs.getBytes(6))),
                                 optionalString(rs, 7).map(Codec.messageId)))
    }
  }

  def acknowledge(owner: UserAlias, channel: ChannelKind, ids: Seq[MessageId]): Int =
    if ids.isEmpty then 0
    else locked {
      val marks = ids.map(_ => "?").mkString(", ")
      prepared(s"""UPDATE delivery SET acknowledged = 1
                  |WHERE recipient = ? AND channel = ? AND state = 'stored' AND acknowledged = 0
                  |  AND message_id IN ($marks)""".stripMargin) { st =>
        st.setString(1, owner.value)
        st.setString(2, channel.name)
        ids.zipWithIndex.foreach((id, i) => st.setString(i + 3, id.value))
        st.executeUpdate()
      }
    }

  def mailboxUsage(owner: UserAlias, channel: ChannelKind): MailboxUsage = locked {
    prepared("""SELECT COUNT(*), COALESCE(SUM(LENGTH(m.body)), 0) FROM delivery d JOIN message m ON m.id = d.message_id
               |WHERE d.recipient = ? AND d.channel = ? AND d.state = 'stored' AND d.acknowledged = 0""".stripMargin) { st =>
      st.setString(1, owner.value)
      st.setString(2, channel.name)
      rows(st)(rs => MailboxUsage(rs.getInt(1), rs.getLong(2))).head
    }
  }

  def deliveredAs(recipient: UserAlias, channel: ChannelKind, ref: String): Option[Original] = locked {
    prepared("""SELECT m.id, m.sender FROM attempt a JOIN delivery d ON d.id = a.delivery_id JOIN message m ON m.id = d.message_id
               |WHERE a.channel = ? AND a.detail = ? AND a.outcome = 'sent' AND d.recipient = ? AND m.kind = ?
               |ORDER BY a.rowid DESC LIMIT 1""".stripMargin) { st =>
      st.setString(1, channel.name)
      st.setString(2, ref)
      st.setString(3, recipient.value)
      st.setString(4, Codec.kind(MessageKind.Message))
      rows(st)(rs => Original(Codec.messageId(rs.getString(1)), Codec.alias(rs.getString(2)))).headOption
    }
  }

  def received(recipient: UserAlias, id: MessageId): Boolean = locked {
    prepared("""SELECT 1 FROM delivery d JOIN message m ON m.id = d.message_id
               |WHERE d.message_id = ? AND d.recipient = ? AND m.kind = ? LIMIT 1""".stripMargin) { st =>
      st.setString(1, id.value)
      st.setString(2, recipient.value)
      st.setString(3, Codec.kind(MessageKind.Message))
      rows(st)(_ => ()).nonEmpty
    }
  }

  def purge(before: Timestamp, max: Int): Int = transaction {
    val old = prepared("""SELECT m.id FROM message m WHERE m.created < ? AND NOT EXISTS
                         |  (SELECT 1 FROM delivery d WHERE d.message_id = m.id AND NOT
                         |    (d.state IN ('delivered', 'failed') OR (d.state = 'stored' AND d.acknowledged = 1)))
                         |LIMIT ?""".stripMargin) { st =>
      st.setLong(1, before.epochMilli)
      st.setInt(2, max)
      rows(st)(_.getString(1))
    }
    for sql <- Seq("DELETE FROM attempt WHERE delivery_id IN (SELECT id FROM delivery WHERE message_id = ?)",
                   "DELETE FROM delivery WHERE message_id = ?", "DELETE FROM message WHERE id = ?") do
      prepared(sql) { st =>
        old.foreach { id =>
          st.setString(1, id)
          st.executeUpdate()
        }
      }
    old.size
  }

  /** Closes the connection. */
  def close(): Unit = locked(conn.close())

  private def setOptionalString(st: PreparedStatement, i: Int, v: Option[String]): Unit =
    v.fold(st.setNull(i, Types.VARCHAR))(st.setString(i, _))

  private def setOptionalLong(st: PreparedStatement, i: Int, v: Option[Long]): Unit =
    v.fold(st.setNull(i, Types.INTEGER))(st.setLong(i, _))

  private def optionalString(rs: ResultSet, i: Int): Option[String] = Option(rs.getString(i))

  private def optionalLong(rs: ResultSet, i: Int): Option[Long] =
    val v = rs.getLong(i)
    if rs.wasNull() then None else Some(v)

/** Opens [[SqliteMessageStore]] values. */
object SqliteMessageStore:

  /** Opens or creates the database, turns on write-ahead logging, foreign keys and the overwriting of
   *  what is deleted, and applies the migrations. The connection comes from the SQLite driver itself, not from
   *  `DriverManager`, whose JVM-wide registry hides a driver loaded by another class loader.
   *  A new database is for its owner only; one that is open to others is warned about (F_0053).
   *  @param path the database file
   *  @return the store, which the caller closes */
  def open(path: Path): SqliteMessageStore =
    DatabaseFile.prepare(path).foreach(System.getLogger("keryx.store").log(System.Logger.Level.WARNING, _))
    val conn = org.sqlite.JDBC.createConnection(s"jdbc:sqlite:${path.toAbsolutePath}", Properties())
    try
      Using.resource(conn.createStatement()) { st =>
        st.execute("PRAGMA journal_mode = WAL")
        st.execute("PRAGMA foreign_keys = ON")
        // A deleted message is overwritten: otherwise its text stays in the file until the room is used again.
        st.execute("PRAGMA secure_delete = ON")
      }
      Migrations.apply(conn)
      SqliteMessageStore(conn)
    catch
      case e: Exception =>
        conn.close()
        throw e

/** A delivery state as its columns.
 *  @param name        the state's name
 *  @param channel     the channel, for `attempting`, `delivered` and `stored`
 *  @param attempt     the attempt's number, for `attempting`
 *  @param nextAttempt the next round, for `deferred`
 *  @param reason      the reason, for `failed` */
private[store] final case class StateRow(name: String, channel: Option[String], attempt: Option[Int],
                                         nextAttempt: Option[Long], reason: Option[String])

/** An attempt's outcome as its columns.
 *  @param name         the outcome's name
 *  @param detail       its reason, if any
 *  @param retryAfterMs the wait the channel asked for, if any */
private[store] final case class OutcomeRow(name: String, detail: Option[String], retryAfterMs: Option[Long])

/** The mapping between the model and the columns. Unknown values throw: they mean the database
 *  was changed outside Keryx. */
private[store] object Codec:

  private def corrupt(what: String, value: String): Nothing =
    throw IllegalStateException(s"the database holds an unknown $what '$value'")

  def alias(s: String): UserAlias = UserAlias.parse(s).fold(_ => corrupt("alias", s), identity)

  def messageId(s: String): MessageId = MessageId.parse(s).getOrElse(corrupt("message ID", s))

  def channel(s: String): ChannelKind = ChannelKind.parse(s).getOrElse(corrupt("channel", s))

  def kind(k: MessageKind): String = k match
    case MessageKind.Message => "message"
    case MessageKind.Status  => "status"

  def kind(s: String): MessageKind = s match
    case "message" => MessageKind.Message
    case "status"  => MessageKind.Status
    case other     => corrupt("message kind", other)

  def state(s: DeliveryState): StateRow = s match
    case DeliveryState.Accepted          => StateRow("accepted", None, None, None, None)
    case DeliveryState.Attempting(c, n)  => StateRow("attempting", Some(c.name), Some(n), None, None)
    case DeliveryState.Deferred(t)       => StateRow("deferred", None, None, Some(t.epochMilli), None)
    case DeliveryState.Delivered(c)      => StateRow("delivered", Some(c.name), None, None, None)
    case DeliveryState.Stored(c)         => StateRow("stored", Some(c.name), None, None, None)
    case DeliveryState.Failed(r)         => StateRow("failed", None, None, None, Some(r))

  def state(r: StateRow): DeliveryState = (r.name, r) match
    case ("accepted", _)                                          => DeliveryState.Accepted
    case ("attempting", StateRow(_, Some(c), Some(n), _, _))      => DeliveryState.Attempting(channel(c), n)
    case ("deferred", StateRow(_, _, _, Some(t), _))              => DeliveryState.Deferred(Timestamp.ofEpochMilli(t))
    case ("delivered", StateRow(_, Some(c), _, _, _))             => DeliveryState.Delivered(channel(c))
    case ("stored", StateRow(_, Some(c), _, _, _))                => DeliveryState.Stored(channel(c))
    case ("failed", StateRow(_, _, _, _, reason))                 => DeliveryState.Failed(reason.getOrElse(""))
    case (other, _)                                               => corrupt("delivery state", other)

  def outcome(o: DeliveryOutcome): OutcomeRow = o match
    case DeliveryOutcome.Sent(ref)        => OutcomeRow("sent", ref, None)
    case DeliveryOutcome.Transient(r, ra) => OutcomeRow("transient", Some(r), ra.map(_.toMillis))
    case DeliveryOutcome.Permanent(r)     => OutcomeRow("permanent", Some(r), None)
    case DeliveryOutcome.Ambiguous(r)     => OutcomeRow("ambiguous", Some(r), None)

  def outcome(r: OutcomeRow): DeliveryOutcome = r.name match
    case "sent"      => DeliveryOutcome.Sent(r.detail)
    case "transient" => DeliveryOutcome.Transient(r.detail.getOrElse(""), r.retryAfterMs.map(_.millis))
    case "permanent" => DeliveryOutcome.Permanent(r.detail.getOrElse(""))
    case "ambiguous" => DeliveryOutcome.Ambiguous(r.detail.getOrElse(""))
    case other       => corrupt("attempt outcome", other)
