package it.grypho.scala.keryx
package xmpp

import core.DeliveryOutcome

/** A chat message received over XMPP.
 *  @param from      the sender's address, without the resource, as the servers assert it
 *  @param text      its text, without the quoted text of the message it replies to; empty if encrypted
 *  @param replyTo   the ID of the message it replies to, if it is a native reply (XEP-0461)
 *  @param encrypted whether its text is encrypted, so Keryx cannot read it */
final case class IncomingChat(from: String, text: String, replyTo: Option[String] = None, encrypted: Boolean = false)

/** Keryx's own XMPP account.
 *  @param address  its address
 *  @param password its password
 *  @param host     the server's host name, if it is not the one DNS gives for the address
 *  @param port     the server's port, used with `host` */
final case class XmppAccount(address: String, password: String, host: Option[String] = None, port: Int = 5222):

  /** The address alone: the password is never shown. */
  override def toString: String = s"XmppAccount($address)"

/** A connection to the XMPP network that is kept up. [[SmackLink]] in use, a fake in tests. */
trait XmppLink:

  /** Begins to connect, and returns at once.
   *  @param onMessage what to do with each chat message received; called one message at a time */
  def start(onMessage: IncomingChat => Unit): Unit

  /** Sends a chat message, and waits until the server has taken it.
   *  @param to   the recipient's address
   *  @param text the text
   *  @return what the attempt produced; `Sent` holds the message's XMPP ID */
  def send(to: String, text: String): DeliveryOutcome

  /** Disconnects. */
  def stop(): Unit
