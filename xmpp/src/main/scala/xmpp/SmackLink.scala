package it.grypho.scala.keryx
package xmpp

import core.DeliveryOutcome
import core.DeliveryOutcome.*
import org.jivesoftware.smack.{ConnectionListener, SmackException}
import org.jivesoftware.smack.ConnectionConfiguration.SecurityMode
import org.jivesoftware.smack.filter.{StanzaFilter, StanzaTypeFilter}
import org.jivesoftware.smack.packet.{Message, StandardExtensionElement, Stanza, StanzaError, XmlElement}
import org.jivesoftware.smack.roster.Roster
import org.jivesoftware.smack.sasl.{SASLError, SASLErrorException}
import org.jivesoftware.smack.tcp.{XMPPTCPConnection, XMPPTCPConnectionConfiguration}
import org.jivesoftware.smackx.ping.PingManager
import org.jxmpp.jid.impl.JidCreate

import java.util.concurrent.{CountDownLatch, TimeUnit}
import scala.annotation.tailrec
import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*
import scala.util.control.NonFatal

/** The figures of [[SmackLink]], first guesses.
 *  @param replyTimeout how long to wait for the server's answer
 *  @param pingEvery    how often an idle connection is checked
 *  @param firstWait    the wait before connecting again; it doubles after each failure
 *  @param maxWait      the longest of these waits */
final case class LinkSettings(replyTimeout: FiniteDuration = 10.seconds, pingEvery: FiniteDuration = 1.minute,
                              firstWait: FiniteDuration = 1.second, maxWait: FiniteDuration = 1.minute)

/** An [[XmppLink]] over Smack (DN14). A new connection replaces a broken one, so no state of a stream
 *  outlives it. A server handles a client's stanzas in order (RFC 6120, 10.1): when it answers the
 *  ping sent after a message, it has taken the message, and an error it had for it has arrived.
 *  @param account    Keryx's account
 *  @param settings   the figures
 *  @param requireTls whether to refuse a server without TLS; `false` in tests only, since the password
 *                    and every message would travel in clear */
final class SmackLink(account: XmppAccount, settings: LinkSettings = LinkSettings(), requireTls: Boolean = true)
    extends XmppLink:

  private val log = System.getLogger("keryx.xmpp")

  private val stopping = CountDownLatch(1)

  /** Opens when the first attempt to connect has ended, so messages waiting at start are not deferred. */
  private val firstTried = CountDownLatch(1)

  @volatile private var current = Option.empty[XMPPTCPConnection]
  @volatile private var thread  = Option.empty[Thread]

  def start(onMessage: IncomingChat => Unit): Unit =
    thread = Some(Thread.ofVirtual().name("keryx-xmpp").start { () =>
      try keepConnected(onMessage, settings.firstWait)
      catch case _: InterruptedException => ()
    })

  def stop(): Unit =
    stopping.countDown()
    current.foreach(_.disconnect())
    thread.foreach { t =>
      t.interrupt()
      t.join(5_000)
    }

  @tailrec
  private def keepConnected(onMessage: IncomingChat => Unit, wait: FiniteDuration): Unit =
    val pause = session(onMessage) match
      case SmackLink.Ending.Worked  => settings.firstWait
      case SmackLink.Ending.Failed  => wait
      case SmackLink.Ending.Refused => settings.maxWait
    if !stopping.await(pause.toMillis, TimeUnit.MILLISECONDS) then
      keepConnected(onMessage, (pause * 2).min(settings.maxWait))

  /** One connection, from its opening until it breaks.
   *  @return how it ended */
  private def session(onMessage: IncomingChat => Unit): SmackLink.Ending =
    val connection = XMPPTCPConnection(configuration)
    val broken     = CountDownLatch(1)
    connection.setUseStreamManagement(false)
    connection.setReplyTimeout(settings.replyTimeout.toMillis)
    Roster.getInstanceFor(connection).setRosterLoadedAtLogin(false) // the users are in Keryx's configuration
    connection.addSyncStanzaListener(s => receive(s, onMessage), StanzaTypeFilter.MESSAGE)
    connection.addConnectionListener(new ConnectionListener {
      override def connectionClosed(): Unit                    = broken.countDown()
      override def connectionClosedOnError(e: Exception): Unit = broken.countDown()
    })
    try
      connection.connect()
      connection.login()
      current = Some(connection)
      firstTried.countDown()
      log.log(System.Logger.Level.INFO, s"xmpp connected as ${account.address}")
      while !broken.await(settings.pingEvery.toMillis, TimeUnit.MILLISECONDS) && answers(connection) do ()
      if stopping.getCount > 0 then log.log(System.Logger.Level.WARNING, "xmpp connection lost")
      SmackLink.Ending.Worked
    catch
      case e: SASLErrorException if e.getSASLFailure.getSASLError != SASLError.temporary_auth_failure =>
        log.log(System.Logger.Level.WARNING, s"xmpp: the server refused the login of ${account.address} " +
          s"(${e.getSASLFailure.getSASLError}): check the account, and its password in the secrets file")
        SmackLink.Ending.Refused
      case NonFatal(e) =>
        log.log(System.Logger.Level.WARNING, s"xmpp cannot connect: ${e.getClass.getSimpleName}: ${e.getMessage}")
        SmackLink.Ending.Failed
    finally
      current = None
      firstTried.countDown()
      connection.instantShutdown()

  private def configuration: XMPPTCPConnectionConfiguration =
    val builder = XMPPTCPConnectionConfiguration.builder()
      .setXmppAddressAndPassword(account.address, account.password)
      .setResource("keryx")
      .setSecurityMode(if requireTls then SecurityMode.required else SecurityMode.disabled)
      .setConnectTimeout(settings.replyTimeout.toMillis.toInt)
    account.host.fold(builder)(h => builder.setHost(h).setPort(account.port)).build()

  /** Whether the server answers a ping in time. */
  private def answers(connection: XMPPTCPConnection): Boolean =
    try PingManager.getInstanceFor(connection).pingMyServer(false, settings.replyTimeout.toMillis)
    catch case _: SmackException.NotConnectedException => false

  def send(to: String, text: String): DeliveryOutcome =
    firstTried.await(settings.replyTimeout.toMillis, TimeUnit.MILLISECONDS)
    current.fold(SmackLink.NotConnected)(send(_, to, text))

  private def send(connection: XMPPTCPConnection, to: String, text: String): DeliveryOutcome =
    val recipient = JidCreate.entityBareFrom(to)
    val message   = connection.getStanzaFactory.buildMessageStanza().to(recipient).ofType(Message.Type.chat)
      .setBody(SmackLink.legal(text)).build()
    val errors: StanzaFilter = {
      case m: Message => m.getType == Message.Type.error && m.getStanzaId == message.getStanzaId &&
        Option(m.getFrom).forall(_.asBareJid == recipient)
      case _          => false
    }
    val bounced = connection.createStanzaCollector(errors)
    try
      connection.sendStanza(message)
      val answered = answers(connection)
      Option(bounced.pollResult[Message]()) match
        case Some(m)          => SmackLink.outcome(Option(m.getError))
        case None if answered => Sent(Some(message.getStanzaId))
        case None             => Ambiguous("no answer from the XMPP server")
    catch case _: SmackException.NotConnectedException => SmackLink.NotConnected
    finally bounced.cancel()

  /** Passes a chat message on. An error is logged: it may concern a message already taken as sent. */
  private def receive(stanza: Stanza, onMessage: IncomingChat => Unit): Unit = stanza match
    case m: Message if m.getType == Message.Type.error =>
      val reason = Option(m.getError).fold("no reason given")(_.getCondition.toString)
      log.log(System.Logger.Level.WARNING, s"xmpp message ${m.getStanzaId} to ${m.getFrom} came back: $reason")
    case m: Message if m.getType == Message.Type.chat || m.getType == Message.Type.normal =>
      SmackLink.incoming(m).foreach { chat =>
        try onMessage(chat)
        catch case NonFatal(e) => log.log(System.Logger.Level.ERROR, s"xmpp message ${m.getStanzaId} failed", e)
      }
    case _ => ()

/** Reading and writing XMPP messages. */
object SmackLink:

  /** How a connection ended, which decides the wait before the next one. */
  private enum Ending:
    /** It logged in, and broke later. */
    case Worked
    /** It did not get as far as the login's end. */
    case Failed
    /** The server refused the login: trying again soon would not help, and could get Keryx blocked. */
    case Refused

  private val NotConnected = Transient("not connected to the XMPP server", None)

  /** The outcome an error stands for: worth a retry only if its type says to wait. */
  private def outcome(error: Option[StanzaError]): DeliveryOutcome =
    val reason = error.fold("refused by the XMPP server")(_.getCondition.toString)
    if error.exists(_.getType == StanzaError.Type.WAIT) then Transient(reason, None) else Permanent(reason)

  /** The text with each character XML cannot carry replaced: one of them would make the server close
   *  the connection.
   *  @param text any text
   *  @return the text as it can be sent */
  private[xmpp] def legal(text: String): String =
    def allowed(c: Int): Boolean =
      c == '\t' || c == '\n' || c == '\r' || (c >= 0x20 && c <= 0xD7FF) || (c >= 0xE000 && c <= 0xFFFD) || c >= 0x10000
    val points = text.codePoints().map(c => if allowed(c) then c else 0xFFFD).toArray
    String(points, 0, points.length)

  /** The namespaces of OMEMO: the one most clients use, and those of the later versions. */
  private val Omemo = Set("eu.siacs.conversations.axolotl", "urn:xmpp:omemo:1", "urn:xmpp:omemo:2")

  /** Whether a message's text is encrypted: its body, if any, only stands in for it. An OMEMO message
   *  with neither body nor payload just exchanges keys. */
  private def isEncrypted(m: Message): Boolean =
    val hasBody = Option(m.getBody).isDefined
    m.getExtensions.asScala.exists { e =>
      (e.getElementName, e.getNamespace) match
        case ("encryption", "urn:xmpp:eme:0") => hasBody // XEP-0380: names the method, whatever it is
        case ("encrypted", ns) if Omemo(ns)    => hasBody || hasPayload(e)
        case ("openpgp", "urn:xmpp:openpgp:0") | ("x", "jabber:x:encrypted") => true
        case _ => false
    }

  private def hasPayload(encrypted: XmlElement): Boolean = encrypted match
    case e: StandardExtensionElement => e.getElements.asScala.exists(_.getElementName == "payload")
    case _                           => true

  /** A message as Keryx reads it, if it has a sender and a text, readable or not. */
  private def incoming(m: Message): Option[IncomingChat] =
    if isEncrypted(m) then
      Option(m.getFrom).map(from => IncomingChat(from.asBareJid.toString, "", encrypted = true))
    else readable(m)

  private def readable(m: Message): Option[IncomingChat] =
    val extensions = m.getExtensions.asScala.toSeq.collect { case e: StandardExtensionElement => e }
    val replyTo = extensions.find(e => e.getElementName == "reply" && e.getNamespace == "urn:xmpp:reply:0")
      .flatMap(e => Option(e.getAttributeValue("id")))
    for from <- Option(m.getFrom); body <- Option(m.getBody)
    yield IncomingChat(from.asBareJid.toString, replyTo.fold(body)(_ => withoutQuotes(body, quotes(extensions, body))),
                       replyTo)

  /** Where the text repeats the message answered, for clients that do not know replies (XEP-0428). */
  private def quotes(extensions: Seq[StandardExtensionElement], body: String): Seq[(Int, Int)] =
    for
      e     <- extensions
      if e.getElementName == "fallback" && e.getAttributeValue("for") == "urn:xmpp:reply:0"
      range <- e.getElements.asScala.toSeq
      if range.getElementName == "body"
    yield
      def at(name: String, default: Int): Int =
        Option(range.getAttributeValue(name)).flatMap(_.toIntOption).getOrElse(default)
      (at("start", 0), at("end", body.codePointCount(0, body.length)))

  /** The text without some ranges, given as start, and end excluded, in code points. */
  private def withoutQuotes(body: String, ranges: Seq[(Int, Int)]): String =
    val kept = body.codePoints().toArray.zipWithIndex
      .collect { case (c, i) if !ranges.exists((from, until) => i >= from && i < until) => c }
    String(kept, 0, kept.length)
