package it.grypho.scala.keryx
package xmpp

import core.*
import org.scalatest.flatspec.AnyFlatSpec
import testkit.*

import scala.collection.mutable

/** F_0013: who may speak to Keryx over XMPP. The chat rules themselves are tested through Telegram. */
class XmppInboundTest extends AnyFlatSpec:

  private def alias(s: String): UserAlias = UserAlias.parse(s).fold(e => fail(e), identity)

  private val owner = alias("owner")
  private val agent = alias("agent")

  private final class Fixture extends Relay:
    val sent    = mutable.Buffer.empty[(UserAlias, ChannelKind, String, String, Option[MessageId])]
    val replies = mutable.Buffer.empty[(String, String)]
    val ignored = mutable.Buffer.empty[String]
    val inbound = XmppInbound(Map(ChannelIdentity(ChannelKind.Xmpp, "owner@example.org") -> owner).get, this,
                              (to, text) => replies += (to -> text), ignored += _, ManualClock())

    def send(sender: UserAlias, origin: ChannelKind, to: String, via: Option[ChannelKind], text: String,
             inReplyTo: Option[MessageId]): Either[String, MessageId] =
      sent += ((sender, origin, to, text, inReplyTo))
      Right(CountingIds.id(1))
    def original(reader: UserAlias, channel: ChannelKind, ref: String): Option[Original] =
      Option.when(channel == ChannelKind.Xmpp && ref == "m7")(Original(CountingIds.id(7), agent))
    def recipients(sender: UserAlias): Seq[UserAlias] = Seq(agent)
    def groups(sender: UserAlias): Seq[UserAlias] = Nil
    def mailbox(who: UserAlias, channel: ChannelKind, max: Int): Seq[MailboxItem] = Nil
    def acknowledge(who: UserAlias, channel: ChannelKind, ids: Seq[MessageId]): Int = 0

  "a known address" should "have its /to relayed, and get the answer" in {
    val f = Fixture()
    f.inbound.handle(IncomingChat("owner@example.org", "/to agent hello"))
    assert(f.sent.toSeq == Seq((owner, ChannelKind.Xmpp, "agent", "hello", None)))
    assert(f.replies.toSeq == Seq("owner@example.org" -> "keryx: accepted #0001"))
  }

  it should "answer a relayed message with a native reply" in {
    val f = Fixture()
    f.inbound.handle(IncomingChat("owner@example.org", "yes", Some("m7")))
    assert(f.sent.toSeq == Seq((owner, ChannelKind.Xmpp, "agent", "yes", Some(CountingIds.id(7)))))
  }

  "an encrypted message" should "not be relayed, and its sender should be told so once a minute (F_0064)" in {
    val f = Fixture()
    f.inbound.handle(IncomingChat("owner@example.org", "hello"))
    f.inbound.handle(IncomingChat("owner@example.org", "", Some("m7"), encrypted = true))
    f.inbound.handle(IncomingChat("owner@example.org", "", encrypted = true))
    assert(f.sent.isEmpty)
    assert(f.replies.size == 2)
    assert(f.replies.head._2.startsWith("keryx: not a command"))
    assert(f.replies.last == "owner@example.org" -> s"keryx: ${ChatHandler.Unreadable}")
  }

  "a stranger" should "get no answer, and be logged" in {
    val f = Fixture()
    f.inbound.handle(IncomingChat("mallory@example.net", "/to agent hello"))
    f.inbound.handle(IncomingChat("mallory@example.net", "", encrypted = true))
    assert(f.sent.isEmpty && f.replies.isEmpty)
    assert(f.ignored.toSeq == Seq.fill(2)("xmpp: stranger mallory@example.net"))
  }
