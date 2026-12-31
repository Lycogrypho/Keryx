package it.grypho.scala.keryx
package xmpp

import java.io.{IOException, InputStreamReader}
import java.net.{InetAddress, ServerSocket, Socket}
import java.nio.charset.StandardCharsets.UTF_8
import java.util.concurrent.ConcurrentLinkedQueue
import scala.jdk.CollectionConverters.*

/** Enough of an XMPP server, without TLS, for one client to log in, send and receive.
 *  @param bounces    the error, as its type and condition, for messages to some addresses
 *  @param bounceFrom the sender such an error claims, if it is not the address itself
 *  @param refusal    the condition every login is refused with, if it is */
final class FakeXmppServer(bounces: Map[String, (String, String)] = Map.empty, bounceFrom: Option[String] = None,
                           refusal: Option[String] = None):

  private val listener = ServerSocket(0, 10, InetAddress.getLoopbackAddress)
  private val elements = ConcurrentLinkedQueue[String]()
  private val Element  =
    """(?s)^\s*(?:<\?xml[^>]*\?>\s*)?(<stream:stream[^>]*>|</stream:stream>|<(\w+)\b(?:[^>]*/>|.*?</\2>))""".r

  @volatile private var client = Option.empty[Socket]

  /** Whether to leave every request after the login without an answer. */
  @volatile var silent: Boolean = false

  /** The port. */
  val port: Int = listener.getLocalPort

  /** What clients sent, by element name, oldest first. */
  def received(name: String): Seq[String] = elements.asScala.toSeq.filter(_.startsWith(s"<$name"))

  /** Sends XML to the client. */
  def push(xml: String): Unit = client.foreach(write(_, xml))

  /** Breaks the client's connection. */
  def drop(): Unit = client.foreach(_.close())

  /** Stops. */
  def close(): Unit =
    listener.close()
    drop()

  Thread.ofVirtual().start { () =>
    try
      while true do
        val socket = listener.accept()
        client = Some(socket)
        Thread.ofVirtual().start(() => try serve(socket) catch case _: IOException => ())
    catch case _: IOException => ()
  }

  private def write(socket: Socket, xml: String): Unit = socket.synchronized {
    socket.getOutputStream.write(xml.getBytes(UTF_8))
    socket.getOutputStream.flush()
  }

  private def serve(socket: Socket): Unit =
    val in       = InputStreamReader(socket.getInputStream, UTF_8)
    val chunk    = Array.ofDim[Char](8192)
    var text     = ""
    var loggedIn = false
    var n        = in.read(chunk)
    while n >= 0 do
      text += String(chunk, 0, n)
      var next = Element.findFirstMatchIn(text)
      while next.isDefined do
        next.foreach { m =>
          text = text.substring(m.end)
          loggedIn = answer(socket, m.group(1), loggedIn)
          elements.add(m.group(1))
        }
        next = Element.findFirstMatchIn(text)
      n = in.read(chunk)

  private def attribute(xml: String, name: String): String =
    s"""\\b$name=['"]([^'"]*)['"]""".r.findFirstMatchIn(xml.takeWhile(_ != '>')).fold("")(_.group(1))

  /** Answers one element.
   *  @return whether the client is logged in now */
  private def answer(socket: Socket, xml: String, loggedIn: Boolean): Boolean =
    val id = attribute(xml, "id")
    val to = attribute(xml, "to")
    if xml.startsWith("<stream:stream") then
      val features =
        if loggedIn then "<bind xmlns='urn:ietf:params:xml:ns:xmpp-bind'/>"
        else "<mechanisms xmlns='urn:ietf:params:xml:ns:xmpp-sasl'><mechanism>PLAIN</mechanism></mechanisms>"
      write(socket, "<?xml version='1.0'?><stream:stream xmlns='jabber:client' " +
        "xmlns:stream='http://etherx.jabber.org/streams' from='localhost' id='s1' version='1.0'>" +
        s"<stream:features>$features</stream:features>")
    else if xml == "</stream:stream>" then write(socket, xml)
    else if xml.startsWith("<auth") then
      write(socket, refusal.fold("<success xmlns='urn:ietf:params:xml:ns:xmpp-sasl'/>")(c =>
        s"<failure xmlns='urn:ietf:params:xml:ns:xmpp-sasl'><$c/></failure>"))
    else if xml.startsWith("<iq") && xml.contains("urn:ietf:params:xml:ns:xmpp-bind") then
      write(socket, s"<iq type='result' id='$id'><bind xmlns='urn:ietf:params:xml:ns:xmpp-bind'>" +
        "<jid>keryx@localhost/keryx</jid></bind></iq>")
    else if xml.startsWith("<iq") && !silent then
      write(socket, s"<iq type='result' id='$id'${if to.isEmpty then "" else s" from='$to'"}/>")
    else if xml.startsWith("<message") then
      bounces.get(to).foreach { (kind, condition) =>
        val from = bounceFrom.getOrElse(to)
        write(socket, s"<message type='error' id='$id' from='$from' to='keryx@localhost/keryx'><error type='$kind'>" +
          s"<$condition xmlns='urn:ietf:params:xml:ns:xmpp-stanzas'/></error></message>")
      }
    loggedIn || (xml.startsWith("<auth") && refusal.isEmpty)
