package it.grypho.scala.keryx
package testkit

import core.*

import scala.collection.mutable
import scala.concurrent.duration.FiniteDuration

/** A clock the test moves by hand. `sleep` advances it, so code that waits runs at once.
 *  @param start the first time, in epoch milliseconds */
final class ManualClock(start: Long = 1_000_000L) extends Clock:
  private var current = Timestamp.ofEpochMilli(start)

  def now(): Timestamp = synchronized(current)

  /** Moves the clock forward.
   *  @param d how far */
  def advance(d: FiniteDuration): Unit = synchronized { current = current + d }

  /** Every duration passed to [[sleep]], in order. */
  val slept: mutable.Buffer[FiniteDuration] = mutable.Buffer.empty

  /** A `sleep` that advances the clock instead of waiting.
   *  @param d the duration */
  def sleep(d: FiniteDuration): Unit = synchronized { slept += d; current = current + d }

/** IDs 1, 2, 3, ... as message IDs, so tests can predict them. */
final class CountingIds extends IdGenerator:
  private var n = 0

  def next(): MessageId = synchronized {
    n += 1
    CountingIds.id(n)
  }

/** The IDs [[CountingIds]] hands out. */
object CountingIds:

  /** The n-th ID.
   *  @param n its number, below 65536
   *  @return the ID: `n` in the first two bytes, so its short form is `#` and `n` in four hex digits */
  def id(n: Int): MessageId =
    MessageId.fromBytes(IArray.tabulate[Byte](MessageId.Bytes) {
      case 0 => (n >> 8).toByte
      case 1 => n.toByte
      case _ => 0
    })

/** A push adapter that answers from a script and records what it was asked to send.
 *  @param kind     its channel
 *  @param outcomes the answers in order; when they run out, every send is `Sent` */
final class ScriptedAdapter(val kind: ChannelKind, outcomes: DeliveryOutcome*) extends ChannelAdapter:
  private val script = mutable.Queue(outcomes*)

  /** Every call, as (address, text). */
  val sent: mutable.Buffer[(ChannelIdentity, String)] = mutable.Buffer.empty

  def send(to: ChannelIdentity, text: String): DeliveryOutcome = synchronized {
    sent += (to -> text)
    if script.isEmpty then DeliveryOutcome.Sent() else script.dequeue()
  }

/** A [[MessageStore]] in memory, with the semantics of the SQLite one. */
final class MemoryStore extends MessageStore:

  private final case class Row(id: DeliveryId, messageId: MessageId, recipient: UserAlias, state: DeliveryState,
                               deadline: Option[Timestamp], attempts: List[Attempt], acknowledged: Boolean)

  private val messages = mutable.Map.empty[MessageId, Envelope]
  private val rows     = mutable.LinkedHashMap.empty[DeliveryId, Row]
  private var next     = 0L

  private def record(r: Row): DeliveryRecord =
    DeliveryRecord(r.id, messages(r.messageId), r.recipient, r.state, r.deadline, r.attempts)

  def accept(envelope: Envelope, recipient: UserAlias, state: DeliveryState = DeliveryState.Accepted): DeliveryId = synchronized {
    if !messages.contains(envelope.id) then messages(envelope.id) = envelope
    next += 1
    val id = DeliveryId(next)
    rows(id) = Row(id, envelope.id, recipient, state, None, Nil, false)
    id
  }

  def acceptAll(envelope: Envelope, recipients: Seq[UserAlias]): Seq[DeliveryId] =
    synchronized(recipients.map(accept(envelope, _)))

  def update(id: DeliveryId, state: DeliveryState, deadline: Option[Timestamp] = None): Unit = synchronized {
    rows.get(id).foreach(r => rows(id) = r.copy(state = state, deadline = deadline.orElse(r.deadline)))
  }

  def recordAttempt(id: DeliveryId, attempt: Attempt): Unit = synchronized {
    rows.get(id).foreach(r => rows(id) = r.copy(attempts = r.attempts :+ attempt))
  }

  def delivery(id: DeliveryId): Option[DeliveryRecord] = synchronized(rows.get(id).map(record))

  def unfinished(): Seq[DeliveryId] = synchronized {
    rows.values.filterNot(r => r.state.isFinal || r.state.isInstanceOf[DeliveryState.Deferred]).map(_.id).toSeq
  }

  def due(now: Timestamp): Seq[DeliveryId] = synchronized {
    rows.values.collect { case Row(id, _, _, DeliveryState.Deferred(t), _, _, _) if !now.isBefore(t) => id }.toSeq
  }

  private def stored(owner: UserAlias, channel: ChannelKind): Seq[Row] =
    rows.values.filter(r => r.recipient == owner && r.state == DeliveryState.Stored(channel) && !r.acknowledged).toSeq
      .sortBy(r => (messages(r.messageId).received.epochMilli, r.id.value))

  def mailbox(owner: UserAlias, channel: ChannelKind, max: Int): Seq[MailboxItem] = synchronized {
    stored(owner, channel).take(max).map(r => messages(r.messageId).item)
  }

  def deliveredAs(recipient: UserAlias, channel: ChannelKind, ref: String): Option[Original] = synchronized {
    rows.values.toSeq.reverse.find { r =>
      r.recipient == recipient && messages(r.messageId).kind == MessageKind.Message &&
        r.attempts.exists(a => a.channel == channel && a.outcome == DeliveryOutcome.Sent(Some(ref)))
    }.map(r => Original(r.messageId, messages(r.messageId).sender))
  }

  def received(recipient: UserAlias, id: MessageId): Boolean = synchronized {
    rows.values.exists(r => r.recipient == recipient && r.messageId == id && messages(id).kind == MessageKind.Message)
  }

  def acknowledge(owner: UserAlias, channel: ChannelKind, ids: Seq[MessageId]): Int = synchronized {
    val hit = stored(owner, channel).filter(r => ids.contains(r.messageId))
    hit.foreach(r => rows(r.id) = r.copy(acknowledged = true))
    hit.size
  }

  def mailboxUsage(owner: UserAlias, channel: ChannelKind): MailboxUsage = synchronized {
    val items = stored(owner, channel)
    MailboxUsage(items.size, items.map(r => messages(r.messageId).body.size.toLong).sum)
  }

  def purge(before: Timestamp, max: Int): Int = synchronized {
    val old = messages.values.filter(_.received.isBefore(before)).map(_.id)
      .filter(id => rows.values.filter(_.messageId == id).forall(r => r.state match
        case DeliveryState.Stored(_) => r.acknowledged
        case s                       => s.isFinal)).take(max).toSet
    rows.filterInPlace((_, r) => !old(r.messageId))
    messages.filterInPlace((id, _) => !old(id))
    old.size
  }

  def deliveriesOf(id: MessageId): Seq[DeliveryRecord] =
    synchronized(rows.values.filter(_.messageId == id).map(record).toSeq)

  /** Every delivery, for assertions. */
  def all: Seq[DeliveryRecord] = synchronized(rows.values.map(record).toSeq)

/** A [[MessageStore]] whose reads and updates of single deliveries can fail, as a database's do.
 *  @param inner the store behind it
 *  @param fails whether a call throws, given the method's name and the delivery */
final class FaultyStore(inner: MemoryStore, fails: (String, DeliveryId) => Boolean) extends MessageStore:

  export inner.{delivery as _, update as _, all as _, *}

  private def checked(method: String, id: DeliveryId): Unit =
    if fails(method, id) then throw IllegalStateException(s"$method failed, as the test asked")

  def delivery(id: DeliveryId): Option[DeliveryRecord] =
    checked("delivery", id)
    inner.delivery(id)

  def update(id: DeliveryId, state: DeliveryState, deadline: Option[Timestamp] = None): Unit =
    checked("update", id)
    inner.update(id, state, deadline)
