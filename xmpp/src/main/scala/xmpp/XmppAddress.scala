package it.grypho.scala.keryx
package xmpp

import org.jxmpp.jid.impl.JidCreate

import scala.util.Try

/** The XMPP addresses Keryx uses: a user at a server, without a resource. */
object XmppAddress:

  /** Reads an address and brings it to the form servers compare.
   *  @param text the address as written, e.g. `Alice@Example.org`
   *  @return the normal form, e.g. `alice@example.org`, or why the text is not an address */
  def parse(text: String): Either[String, String] =
    Option.when(!text.contains('/'))(text).flatMap(t => Try(JidCreate.entityBareFrom(t).toString).toOption)
      .toRight(s"'$text' is not an XMPP address such as alice@example.org")
