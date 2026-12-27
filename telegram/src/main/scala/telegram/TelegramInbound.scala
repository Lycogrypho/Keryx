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
        case Some(user) => serve(user, m.chatId.toString, m.text.getOrElse(""))
  }

  private def serve(user: UserAlias, chat: String, text: String): Unit =
    def answer(s: String): Unit = reply(chat, ChatCommand.ReplyPrefix + s)
    ChatCommand.parse(text) match
      case ChatCommand.Send(to, via, body) =>
        answer(relay.send(user, ChannelKind.Telegram, to, via, body).fold(identity, id => s"accepted ${id.short}"))
      case ChatCommand.Who =>
        val names = relay.recipients(user).map(_.value)
        answer(if names.isEmpty then "you may write to nobody" else s"you may write to ${names.mkString(", ")}")
      case ChatCommand.Help => answer(ChatCommand.Usage)
      case ChatCommand.Invalid(reason) =>
        if usageDue(user) then answer(s"$reason. ${ChatCommand.Usage}")

  /** Whether the user may get another usage reply: at most one a minute, so Keryx cannot be made to
   *  answer every line of a flood. */
  private def usageDue(user: UserAlias): Boolean = synchronized {
    val now = clock.now()
    val due = lastUsage.get(user).forall(last => !now.isBefore(last + 1.minute))
    if due then lastUsage(user) = now
    due
  }
