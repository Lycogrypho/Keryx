package it.grypho.scala.keryx
package engine

import core.*

import java.nio.charset.StandardCharsets.UTF_8
import scala.concurrent.duration.*

/** A [[Relay]] that applies the abuse limits (DN8) before the relay it wraps: the body cap, the
 *  limit per sender, then the limit per sender–recipient pair and the duplicate check. The last two
 *  apply only to a recipient the sender may address, so an unknown name gets the relay's uniform
 *  error and creates no state. A group counts as one recipient. Refusals are logged with the sender and the reason, never the body.
 *  @param inner    the relay
 *  @param settings the limits
 *  @param clock    the clock */
final class GuardedRelay(inner: Relay, settings: LimitSettings, clock: Clock) extends Relay:

  private val log        = System.getLogger("keryx.limits")
  private val perSender  = RateLimiter[UserAlias](settings.senderPerMinute, 1.minute, settings.maxKeys, clock)
  private val perPair    = RateLimiter[(UserAlias, UserAlias)](settings.pairPerMinute, 1.minute, settings.maxKeys, clock)
  private val duplicates = DuplicateFilter(settings.duplicateWindow, clock)

  def send(sender: UserAlias, origin: ChannelKind, to: String, via: Option[ChannelKind], text: String,
           inReplyTo: Option[MessageId] = None): Either[String, MessageId] =
    val addressed = UserAlias.parse(to).toOption
      .filter(name => inner.recipients(sender).contains(name) || inner.groups(sender).contains(name))
    // The same answer to two messages is two messages, so the message answered counts too.
    val content = inReplyTo.fold(text)(id => s"${id.value}\n$text")
    val checked =
      if text.trim.isEmpty then Left("empty message")
      else if text.getBytes(UTF_8).length > settings.maxBodyBytes then
        Left(s"message too long: at most ${settings.maxBodyBytes} bytes")
      else if !perSender.tryAcquire(sender) then Left("too many messages, try again later")
      else
        addressed match
          case Some(r) if !perPair.tryAcquire((sender, r)) => Left(s"too many messages to ${r.value}, try again later")
          case Some(r) if !duplicates.claim(sender, r, content) =>
            Left(s"duplicate of a message sent to ${r.value} in the last ${settings.duplicateWindow}")
          case _ => Right(())
    checked match
      case Left(reason) =>
        log.log(System.Logger.Level.INFO, s"refused a message from ${sender.value}: $reason")
        Left(reason)
      case Right(()) =>
        var taken = false
        try
          val sent = inner.send(sender, origin, to, via, text, inReplyTo)
          taken = sent.isRight
          sent
        finally if !taken then addressed.foreach(duplicates.release(sender, _, content))

  def original(reader: UserAlias, channel: ChannelKind, ref: String): Option[Original] =
    inner.original(reader, channel, ref)

  def recipients(sender: UserAlias): Seq[UserAlias] = inner.recipients(sender)

  def groups(sender: UserAlias): Seq[UserAlias] = inner.groups(sender)

  def mailbox(owner: UserAlias, channel: ChannelKind, max: Int): Seq[MailboxItem] = inner.mailbox(owner, channel, max)

  def acknowledge(owner: UserAlias, channel: ChannelKind, ids: Seq[MessageId]): Int = inner.acknowledge(owner, channel, ids)
