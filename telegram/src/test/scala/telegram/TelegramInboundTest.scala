package it.grypho.scala.keryx
package telegram

import core.*
import org.scalatest.flatspec.AnyFlatSpec
import testkit.*

import scala.collection.mutable
import scala.concurrent.duration.*

/** F_0012: what Keryx does with a Telegram message (DN1, DN6, DN8). */
class TelegramInboundTest extends AnyFlatSpec:

  private def alias(s: String): UserAlias = UserAlias.parse(s).fold(e => fail(e), identity)

  private val owner = alias("owner")
  private val agent = alias("agent")

  private final class FakeRelay(answer: Either[String, MessageId] = Right(CountingIds.id(1))) extends Relay:
    val sent = mutable.Buffer.empty[(UserAlias, ChannelKind, String, Option[ChannelKind], String)]
    def send(sender: UserAlias, origin: ChannelKind, to: String, via: Option[ChannelKind],
             text: String): Either[String, MessageId] =
      sent += ((sender, origin, to, via, text))
      answer
    def recipients(sender: UserAlias): Seq[UserAlias] = Seq(agent, owner)
    def mailbox(who: UserAlias, max: Int): Seq[MailboxItem] = Nil
    def acknowledge(who: UserAlias, ids: Seq[MessageId]): Int = 0

  private final class Fixture(relay: FakeRelay = FakeRelay(), allowBots: Boolean = false):
    val clock   = ManualClock()
    val replies = mutable.Buffer.empty[(String, String)]
    val ignored = mutable.Buffer.empty[String]
    val known   = Map(ChannelIdentity(ChannelKind.Telegram, "1001") -> owner,
                      ChannelIdentity(ChannelKind.Telegram, "3003") -> agent)
    val inbound = TelegramInbound(known.get, relay, (chat, text) => replies += (chat -> text), ignored += _,
                                  allowBots, clock)

    def from(id: Long, text: String, isBot: Boolean = false, privateChat: Boolean = true): Unit =
      inbound.handle(Update(1, Some(IncomingMessage(id, isBot, if privateChat then id else -9, privateChat, Some(text)))))

  "a known user's /to" should "go to the relay, and the answer back to the chat" in {
    val relay = FakeRelay()
    val f     = Fixture(relay)
    f.from(1001, "/to agent via mcp hello")
    assert(relay.sent.toSeq == Seq((owner, ChannelKind.Telegram, "agent", Some(ChannelKind.Mcp), "hello")))
    assert(f.replies.toSeq == Seq("1001" -> "keryx: accepted #0001"))
  }

  it should "report the relay's refusal" in {
    val f = Fixture(FakeRelay(Left(RouteError.UnknownRecipientText)))
    f.from(1001, "/to ghost hi")
    assert(f.replies.toSeq == Seq("1001" -> "keryx: unknown recipient"))
  }

  "/who" should "list the recipients" in {
    val f = Fixture()
    f.from(1001, "/who")
    assert(f.replies.toSeq == Seq("1001" -> "keryx: you may write to agent, owner"))
  }

  "/help" should "show the usage" in {
    val f = Fixture()
    f.from(1001, "/help")
    assert(f.replies.head._2 == "keryx: " + ChatCommand.Usage)
  }

  "other text" should "get the usage, at most once a minute per user" in {
    val f = Fixture()
    f.from(1001, "hello?")
    f.from(1001, "anyone?")
    assert(f.replies.size == 1)
    assert(f.replies.head._2.contains("/to"))
    f.from(3003, "hi")
    assert(f.replies.size == 2)
    f.clock.advance(1.minute)
    f.from(1001, "still there?")
    assert(f.replies.size == 3)
  }

  it should "include the reason when a command is malformed" in {
    val f = Fixture()
    f.from(1001, "/to agent")
    assert(f.replies.head._2.startsWith("keryx: "))
    assert(f.replies.head._2.contains("text"))
  }

  "a stranger" should "get no answer, and be logged" in {
    val relay = FakeRelay()
    val f     = Fixture(relay)
    f.from(9999, "/to owner hi")
    assert(f.replies.isEmpty)
    assert(relay.sent.isEmpty)
    assert(f.ignored.toSeq == Seq("telegram: stranger 9999"))
  }

  "a bot" should "be ignored unless bots are allowed" in {
    val f = Fixture()
    f.from(1001, "/who", isBot = true)
    assert(f.replies.isEmpty)
    assert(f.ignored.toSeq == Seq("telegram: bot 1001"))
    val allowing = Fixture(allowBots = true)
    allowing.from(1001, "/who", isBot = true)
    assert(allowing.replies.size == 1)
  }

  "a message in a group" should "be ignored, since the chat is not the sender" in {
    val f = Fixture()
    f.from(1001, "/who", privateChat = false)
    assert(f.replies.isEmpty)
    assert(f.ignored.size == 1)
  }

  "an update without a message" should "be skipped" in {
    val f = Fixture()
    f.inbound.handle(Update(5, None))
    assert(f.replies.isEmpty && f.ignored.isEmpty)
  }
