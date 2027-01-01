package it.grypho.scala.keryx
package engine

import core.*
import core.DeliveryOutcome.*

import scala.annotation.tailrec
import scala.concurrent.duration.FiniteDuration
import scala.util.control.NonFatal

/** Delivers one delivery: walks the recipient's channels in order, retries and fails over, defers
 *  when every channel failed, and tells the sender what happened (DN7). It blocks while it waits;
 *  the [[Engine]] runs it on virtual threads.
 *  @param store     the store
 *  @param directory the configured users
 *  @param adapters  the push channels' adapters
 *  @param clock     the clock
 *  @param ids       the source of status messages' IDs
 *  @param settings  the engine's figures
 *  @param breakers  the circuit breakers
 *  @param sleep     how to wait between attempts
 *  @param notices   what tells the admin of the channels' outages, if there is an admin */
final class Deliverer(store: MessageStore, directory: Directory, adapters: Map[ChannelKind, ChannelAdapter | ItemAdapter],
                      clock: Clock, ids: IdGenerator, settings: EngineSettings, breakers: Breakers,
                      sleep: FiniteDuration => Unit, notices: Option[OutageNotices] = None):

  private val log = System.getLogger("keryx.engine")

  /** Guards a delivery's change of state together with the look at the message's other deliveries, so
   *  that of several members' deliveries ending at once exactly one reports to the sender. */
  private val settling = Object()

  /** Takes a delivery as far as it goes now. A final delivery, or an unknown one, is left alone.
   *  @param id the delivery */
  def process(id: DeliveryId): Unit =
    store.delivery(id).filterNot(_.state.isFinal).foreach(deliver)

  /** Ends the round of a delivery whose [[process]] threw, as if every channel had failed: it is
   *  deferred within its deadline, or fails at once with no retry TTL. A final delivery is left alone.
   *  @param id the delivery */
  def recover(id: DeliveryId): Unit =
    store.delivery(id).filterNot(_.state.isFinal).foreach(fail(_, List("internal error")))

  private def deliver(record: DeliveryRecord): Unit =
    val now = clock.now()
    val to  = record.recipient.value
    record.deadline.filterNot(d => now.isBefore(d)) match
      case Some(deadline) =>
        val when = Render.time(deadline)
        finish(record, DeliveryState.Failed(s"not delivered before $when"),
               s"could not be delivered to $to before $when")
      case None =>
        directory.user(record.recipient) match
          case None       => fail(record, List(RouteError.UnknownRecipientText))
          case Some(user) =>
            val channels = record.envelope.via.fold(user.channels)(k => user.channels.filter(_.kind == k))
            // The statuses that come here are outage notices: one never goes over the channel it is about.
            walk(record, if record.envelope.kind == MessageKind.Status then channels.filter(_.kind != record.envelope.origin)
                         else channels, Nil)

  /** Tries each channel in turn until one takes the message. */
  @tailrec
  private def walk(record: DeliveryRecord, channels: List[ChannelIdentity], reasons: List[String]): Unit =
    channels match
      case Nil => fail(record, if reasons.isEmpty then List("no channel to try") else reasons.reverse)
      case channel :: rest =>
        attempt(record, channel) match
          case Right(state) =>
            val text = state match
              case DeliveryState.Delivered(k) =>
                val sent = Render.message(record.envelope, k, settings.maxParts)
                s"delivered to ${record.recipient.value} via ${k.name}" +
                  (if sent.cut then s", cut to ${sent.parts.size} parts" else "")
              case _                          => s"stored for ${record.recipient.value} via ${channel.kind.name}"
            finish(record, state, text)
          case Left(reason) =>
            if wantsIntermediate(record) then
              feedback(record, s"not delivered to ${record.recipient.value} via ${channel.kind.name}: $reason")
            walk(record, rest, reason :: reasons)

  /** Tries one channel: the final state it reached, or why it failed. */
  private def attempt(record: DeliveryRecord, channel: ChannelIdentity): Either[String, DeliveryState] =
    channel.kind.mode match
      case ChannelMode.Pull => keep(record, channel.kind)
      case ChannelMode.Push =>
        adapters.get(channel.kind) match
          case None                                                  => Left(s"${channel.kind.name} is not running")
          case Some(_) if !breakers.allows(Service.of(channel.kind, record.recipient), clock.now()) =>
            Left(s"${channel.kind.name} is unavailable")
          case Some(adapter) => push(record, adapter, channel)

  /** Puts the message in the recipient's mailbox, if it has room. */
  private def keep(record: DeliveryRecord, kind: ChannelKind): Either[String, DeliveryState] =
    val outcome = if fits(record.recipient, kind, record.envelope.body) then Sent() else Permanent("mailbox full")
    store.recordAttempt(record.id, Attempt(kind, 1, clock.now(), outcome))
    outcome match
      case Sent(_)           => Right(DeliveryState.Stored(kind))
      case Permanent(reason) => Left(reason)
      case _                 => Left("mailbox unavailable")

  private def fits(owner: UserAlias, channel: ChannelKind, body: Body): Boolean =
    val usage = store.mailboxUsage(owner, channel)
    usage.items < settings.mailboxMaxItems && usage.bytes + body.size <= settings.mailboxMaxBytes

  /** Sends over a push channel, part by part; an item is one part. The parts this channel took in an
   *  earlier round are not sent again. */
  private def push(record: DeliveryRecord, adapter: ChannelAdapter | ItemAdapter,
                   channel: ChannelIdentity): Either[String, DeliveryState] =
    val sent = record.attempts.collect { case Attempt(kind, _, _, Sent(_), part) if kind == channel.kind => part }.toSet
    val sends: List[() => DeliveryOutcome] = adapter match
      case a: ChannelAdapter =>
        Render.message(record.envelope, channel.kind, settings.maxParts).parts.map(text => () => a.send(channel, text))
      case a: ItemAdapter => List(() => a.send(channel, record.envelope.item))
    val left = sends.zipWithIndex.collect { case (send, i) if !sent(i + 1) => (send, i + 1) }
    @tailrec
    def next(parts: List[(() => DeliveryOutcome, Int)]): Either[String, DeliveryState] = parts match
      case Nil => Right(DeliveryState.Delivered(channel.kind))
      case (send, part) :: rest =>
        pushPart(record, channel, send, part, 1) match
          case Left(reason) => Left(reason)
          case Right(())    => next(rest)
    next(left)

  /** Sends one part, retrying a transient failure with backoff. */
  @tailrec
  private def pushPart(record: DeliveryRecord, channel: ChannelIdentity, send: () => DeliveryOutcome, part: Int,
                       n: Int): Either[String, Unit] =
    store.update(record.id, DeliveryState.Attempting(channel.kind, n))
    val outcome = sendOnce(send())
    val now     = clock.now()
    val service = Service.of(channel.kind, record.recipient)
    store.recordAttempt(record.id, Attempt(channel.kind, n, now, outcome, part))
    breakers.record(service, outcome, now).foreach(change => log.log(System.Logger.Level.WARNING, change.toString))
    notices.foreach(_.attempted(service, outcome, now))
    outcome match
      case Sent(_)           => Right(())
      case Permanent(reason) => Left(reason)
      case Transient(reason, after) =>
        retryWait(n, after).filter(_ => breakers.allows(service, now)) match
          case Some(wait) => sleep(wait); pushPart(record, channel, send, part, n + 1)
          case None       => Left(reason)
      case Ambiguous(reason) =>
        retryWait(n, None).filter(_ => breakers.allows(service, now)) match
          case Some(wait) => sleep(wait); pushPart(record, channel, send, part, n + 1)
          case None       => Left(reason)

  /** The wait before the next attempt, or `None` to fail over now. */
  private def retryWait(n: Int, asked: Option[FiniteDuration]): Option[FiniteDuration] =
    if n >= settings.attemptsPerChannel then None
    else asked.fold(Some(settings.backoffFor(n)))(a => Option.when(a <= settings.maxBackoff)(a))

  /** One call to an adapter; an adapter that throws is taken as an ambiguous outcome. */
  private def sendOnce(send: => DeliveryOutcome): DeliveryOutcome =
    try send
    catch case NonFatal(e) => Ambiguous(Option(e.getMessage).getOrElse(e.getClass.getSimpleName))

  /** Every channel failed: fails at once with no retry TTL, else defers to the next round. */
  private def fail(record: DeliveryRecord, reasons: List[String]): Unit =
    val now = clock.now()
    if settings.retryTtl.length <= 0 then
      val reason = reasons.mkString("; ")
      finish(record, DeliveryState.Failed(reason), s"could not be delivered to ${record.recipient.value}: $reason")
    else
      val deadline = record.deadline.getOrElse(now + settings.retryTtl)
      val next     = Seq(now + settings.retryInterval, deadline).min
      // Only the first of a message's deliveries to be deferred gives the notice.
      val first = settling.synchronized {
        val none = !store.deliveriesOf(record.envelope.id).exists(_.deadline.nonEmpty)
        store.update(record.id, DeliveryState.Deferred(next), Some(deadline))
        none
      }
      if first then
        val whom = if toGroup(record) then s"everyone in ${record.envelope.to.value}" else record.recipient.value
        feedback(record, s"not delivered yet to $whom; retrying until ${Render.time(deadline)}")

  /** Ends a delivery. The sender is told once every delivery of the message has ended: about its
   *  recipient, or with a count for a group. */
  private def finish(record: DeliveryRecord, state: DeliveryState, text: String): Unit =
    val all = settling.synchronized {
      store.update(record.id, state)
      store.deliveriesOf(record.envelope.id)
    }
    if all.forall(_.state.isFinal) then feedback(record, if toGroup(record) then summary(record.envelope, all) else text)

  /** Whether a delivery is one member's copy of a message to a group. */
  private def toGroup(record: DeliveryRecord): Boolean = record.envelope.to != record.recipient

  /** How a message to a group ended, naming no member (DN5). */
  private def summary(envelope: Envelope, all: Seq[DeliveryRecord]): String =
    val states  = all.map(_.state)
    val reached = states.count { case DeliveryState.Delivered(_) | DeliveryState.Stored(_) => true; case _ => false }
    val cuts    = states.collect { case DeliveryState.Delivered(k) => k }.distinct
      .map(k => k -> Render.message(envelope, k, settings.maxParts))
      .collect { case (k, sent) if sent.cut => s", cut to ${sent.parts.size} parts on ${k.name}" }
    s"delivered to $reached of ${all.size} in ${envelope.to.value}${cuts.mkString}"

  /** Whether to report each failed channel: as the sender wants, in the first round only, which is
   *  the one before the delivery has a deadline, and never for a group, whose members the text would
   *  name. */
  private def wantsIntermediate(record: DeliveryRecord): Boolean =
    record.deadline.isEmpty && !toGroup(record) && directory.user(record.envelope.sender).exists(_.wantsIntermediateFeedback)

  /** Tells the sender about its message: a status in its mailbox when it wrote from a pull channel,
   *  a prefixed text on its channel when it wrote from a push one. Never about a status, so
   *  statuses cannot loop; a status that cannot be given is logged and dropped. A sender whose token
   *  cannot read a mailbox gets none there: nobody could remove it again (F_0072).
   *  @param record the delivery
   *  @param text   the status, without the message's short ID */
  private def feedback(record: DeliveryRecord, text: String): Unit =
    val envelope = record.envelope
    if envelope.kind == MessageKind.Message then
      val status = s"${envelope.id.short} $text"
      directory.user(envelope.sender) match
        case None => ()
        case Some(sender) =>
          envelope.origin.mode match
            case ChannelMode.Pull if !sender.readsMailbox => ()
            case ChannelMode.Pull =>
              val body = Body.text(status)
              if fits(sender.alias, envelope.origin, body) then
                val note = Envelope(ids.next(), envelope.to, envelope.origin, sender.alias, None, MessageKind.Status,
                                    body, None, clock.now())
                store.accept(note, sender.alias, DeliveryState.Stored(envelope.origin))
              else log.log(System.Logger.Level.WARNING, s"status dropped, mailbox of ${sender.alias.value} full")
            case ChannelMode.Push =>
              for
                adapter  <- adapters.get(envelope.origin).collect { case a: ChannelAdapter => a }
                identity <- sender.channels.find(_.kind == envelope.origin)
              do
                sendOnce(adapter.send(identity, Render.status(status, envelope.origin))) match
                  case Sent(_) => ()
                  case other   => log.log(System.Logger.Level.WARNING, s"status to ${sender.alias.value} not sent: $other")
