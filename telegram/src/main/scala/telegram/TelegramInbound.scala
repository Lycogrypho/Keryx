package it.grypho.scala.keryx
package telegram

import core.*

import scala.collection.mutable
import scala.concurrent.duration.*

/** What Keryx does with a message the bot receives (DN1, DN6, DN8). The sender is identified by
 *  its Telegram user ID, in private chats only: in a group the chat is not the sender. A stranger,
 *  and a bot unless allowed, gets no answer and is logged within the log's own limit.
 *  @param identify  the user a channel identity belongs to
 *  @param relay     the relay
 *  @param reply     sends a text to a chat
 *  @param ignored   logs an ignored message, within its limit
 *  @param allowBots whether a configured user that is a bot is served
 *  @param clock     the clock, for the usage reply's limit */
final class TelegramInbound(identify: ChannelIdentity => Option[UserAlias], relay: Relay,
                            reply: (String, String) => Unit, ignored: String => Unit, allowBots: Boolean,
                            clock: Clock):

  private val lastUsage = mutable.Map.empty[UserAlias, Timestamp]

  /** Handles one update.
   *  @param update the update */
  def handle(update: Update): Unit = update.message.foreach { m =>
    if !m.privateChat then ignored(s"telegram: message in chat ${m.chatId}, not a private chat")
    else if m.isBot && !allowBots then ignored(s"telegram: bot ${m.fromId}")
    else
      identify(ChannelIdentity(ChannelKind.Telegram, m.fromId.toString)) match
        case None       => ignored(s"telegram: stranger ${m.fromId}")
        case Some(user) => serve(user, m)
  }

  private def serve(user: UserAlias, m: IncomingMessage): Unit =
    def answer(s: String): Unit  = reply(m.chatId.toString, ChatCommand.ReplyPrefix + s)
    def explain(s: String): Unit = if usageDue(user) then answer(s)
    def original                 = m.replyTo.flatMap(relay.original(user, ChannelKind.Telegram, _))
    ChatCommand.parse(m.text.getOrElse("")) match
      case ChatCommand.Send(to, via, body) =>
        answer(relay.send(user, ChannelKind.Telegram, to, via, body, original.map(_.id))
          .fold(identity, id => s"accepted ${id.short}"))
      case ChatCommand.Plain(body) if m.replyTo.isDefined =>
        original match
          case Some(o) =>
            // The sender named nobody, so the answer says who gets the message.
            answer(relay.send(user, ChannelKind.Telegram, o.sender.value, None, body, Some(o.id))
              .fold(identity, id => s"accepted ${id.short} for ${o.sender.value}"))
          case None => explain(TelegramInbound.UnknownOriginal)
      case ChatCommand.Plain(_) => explain(s"not a command. ${ChatCommand.Usage}")
      case ChatCommand.Who =>
        val names  = relay.recipients(user).map(_.value)
        val groups = relay.groups(user).map(_.value)
        answer((if names.isEmpty then "you may write to nobody" else s"you may write to ${names.mkString(", ")}") +
          (if groups.isEmpty then "" else s"; groups: ${groups.mkString(", ")}"))
      case ChatCommand.Help => answer(ChatCommand.Usage)
      case ChatCommand.Invalid(reason) => explain(s"$reason. ${ChatCommand.Usage}")

  /** Whether the user may get another usage reply or explanation: at most one a minute, so Keryx
   *  cannot be made to answer every line of a flood, nor loop with a bot that replies to it. */
  private def usageDue(user: UserAlias): Boolean = synchronized {
    val now = clock.now()
    val due = lastUsage.get(user).forall(last => !now.isBefore(last + 1.minute))
    if due then lastUsage(user) = now
    due
  }

/** The texts of [[TelegramInbound]]. */
object TelegramInbound:

  /** The answer to a native reply whose message Keryx cannot place: a status, a usage reply, or a
   *  message it has no Telegram ID for. */
  val UnknownOriginal: String =
    "this is not a relayed message I can place, so your reply was not sent; use /to <alias> <text>"
