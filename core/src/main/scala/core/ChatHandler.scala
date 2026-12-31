package it.grypho.scala.keryx
package core

import scala.collection.mutable
import scala.concurrent.duration.*

/** What Keryx does with a message a known user writes on a chat channel (DN6, DN8): commands, native
 *  replies, and the usage reply. Every chat adapter uses it, after identifying the sender.
 *  @param channel the chat channel
 *  @param relay   the relay
 *  @param clock   the clock, for the usage reply's limit */
final class ChatHandler(channel: ChannelKind, relay: Relay, clock: Clock):

  /** When each user last got a usage reply or an explanation (`false`), and was told of an encrypted
   *  message (`true`): apart, so neither silences the other. */
  private val lastTold = mutable.Map.empty[(UserAlias, Boolean), Timestamp]

  /** Handles one message.
   *  @param user    its sender
   *  @param text    its text
   *  @param replyTo the channel's own ID of the message it replies to, if it is a native reply
   *  @return Keryx's answer to the sender, if it gives one */
  def handle(user: UserAlias, text: String, replyTo: Option[String]): Option[String] =
    def original = replyTo.flatMap(relay.original(user, channel, _))
    val answer = ChatCommand.parse(text) match
      case ChatCommand.Send(to, via, body) =>
        Some(relay.send(user, channel, to, via, body, original.map(_.id)).fold(identity, id => s"accepted ${id.short}"))
      case ChatCommand.Plain(body) if replyTo.isDefined =>
        original match
          case Some(o) =>
            // The sender named nobody, so the answer says who gets the message.
            Some(relay.send(user, channel, o.sender.value, None, body, Some(o.id))
              .fold(identity, id => s"accepted ${id.short} for ${o.sender.value}"))
          case None => explanation(user, ChatHandler.UnknownOriginal)
      case ChatCommand.Plain(_)        => explanation(user, s"not a command. ${ChatCommand.Usage}")
      case ChatCommand.Who             => Some(who(user))
      case ChatCommand.Help            => Some(ChatCommand.Usage)
      case ChatCommand.Invalid(reason) => explanation(user, s"$reason. ${ChatCommand.Usage}")
    answer.map(ChatCommand.ReplyPrefix + _)

  /** Handles an encrypted message, which Keryx cannot read and does not relay (F_0064).
   *  @param user its sender
   *  @return Keryx's answer to the sender, at most once a minute */
  def unreadable(user: UserAlias): Option[String] =
    explanation(user, ChatHandler.Unreadable, encrypted = true).map(ChatCommand.ReplyPrefix + _)

  private def who(user: UserAlias): String =
    val names  = relay.recipients(user).map(_.value)
    val groups = relay.groups(user).map(_.value)
    (if names.isEmpty then "you may write to nobody" else s"you may write to ${names.mkString(", ")}") +
      (if groups.isEmpty then "" else s"; groups: ${groups.mkString(", ")}")

  /** A usage reply or an explanation, at most one a minute per user, so Keryx cannot be made to
   *  answer every line of a flood, nor loop with a bot that replies to it. */
  private def explanation(user: UserAlias, text: String, encrypted: Boolean = false): Option[String] = synchronized {
    val now = clock.now()
    val due = lastTold.get((user, encrypted)).forall(last => !now.isBefore(last + 1.minute))
    if due then lastTold((user, encrypted)) = now
    Option.when(due)(text)
  }

/** The texts of [[ChatHandler]]. */
object ChatHandler:

  /** The answer to an encrypted message Keryx cannot read. It speaks of the next ones too, because they
   *  get no answer within the same minute. */
  val Unreadable: String =
    "I could not read your encrypted message, so it was not sent; the next ones will not be either while this " +
    "chat is encrypted"

  /** The answer to a native reply whose message Keryx cannot place: a status, a usage reply, or a
   *  message it has no channel ID for. */
  val UnknownOriginal: String =
    "this is not a relayed message I can place, so your reply was not sent; use /to <alias> <text>"
