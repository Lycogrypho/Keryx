package it.grypho.scala.keryx
package xmpp

import core.*

/** The XMPP channel's outbound side (DN14): one chat message per attempt.
 *  @param link the connection */
final class XmppAdapter(link: XmppLink) extends ChannelAdapter:

  val kind: ChannelKind = ChannelKind.Xmpp

  def send(to: ChannelIdentity, text: String): DeliveryOutcome = link.send(to.address, text)
