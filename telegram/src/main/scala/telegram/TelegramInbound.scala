package it.grypho.scala.keryx
package telegram

import core.*

/** Who may speak to Keryx through the bot (DN1, DN8); [[core.ChatHandler]] does the rest. The sender is
 *  identified by its Telegram user ID, in private chats only: in a group the chat is not the sender.
 *  A stranger, and a bot unless allowed, gets no answer and is logged within the log's own limit.
 *  @param identify  the user a channel identity belongs to
 *  @param relay     the relay
 *  @param reply     sends a text to a chat
 *  @param ignored   logs an ignored message, within its limit
 *  @param allowBots whether a configured user that is a bot is served
 *  @param clock     the clock, for the usage reply's limit */
final class TelegramInbound(identify: ChannelIdentity => Option[UserAlias], relay: Relay,
                            reply: (String, String) => Unit, ignored: String => Unit, allowBots: Boolean,
                            clock: Clock):

  private val chat = ChatHandler(ChannelKind.Telegram, relay, clock)

  /** Handles one update.
   *  @param update the update */
  def handle(update: Update): Unit = update.message.foreach { m =>
    if !m.privateChat then ignored(s"telegram: message in chat ${m.chatId}, not a private chat")
    else if m.isBot && !allowBots then ignored(s"telegram: bot ${m.fromId}")
    else
      identify(ChannelIdentity(ChannelKind.Telegram, m.fromId.toString)) match
        case None       => ignored(s"telegram: stranger ${m.fromId}")
        case Some(user) => chat.handle(user, m.text.getOrElse(""), m.replyTo).foreach(reply(m.chatId.toString, _))
  }
