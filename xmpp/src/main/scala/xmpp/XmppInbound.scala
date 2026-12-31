package it.grypho.scala.keryx
package xmpp

import core.*

/** Who may speak to Keryx over XMPP (DN8, DN14); [[core.ChatHandler]] does the rest. The sender is
 *  identified by its address, which its own server vouches for. A stranger gets no answer and is
 *  logged within the log's own limit.
 *  @param identify the user a channel identity belongs to
 *  @param relay    the relay
 *  @param reply    sends a text to an address
 *  @param ignored  logs an ignored message, within its limit
 *  @param clock    the clock, for the usage reply's limit */
final class XmppInbound(identify: ChannelIdentity => Option[UserAlias], relay: Relay, reply: (String, String) => Unit,
                        ignored: String => Unit, clock: Clock):

  private val chat = ChatHandler(ChannelKind.Xmpp, relay, clock)

  /** Handles one message.
   *  @param message the message */
  def handle(message: IncomingChat): Unit =
    identify(ChannelIdentity(ChannelKind.Xmpp, message.from)) match
      case None       => ignored(s"xmpp: stranger ${message.from}")
      case Some(user) =>
        val answer = if message.encrypted then chat.unreadable(user) else chat.handle(user, message.text, message.replyTo)
        answer.foreach(reply(message.from, _))
