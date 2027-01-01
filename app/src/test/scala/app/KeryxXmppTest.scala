package it.grypho.scala.keryx
package app

import core.{DeliveryOutcome, SecretStore}
import http.TokenAuth
import org.scalatest.flatspec.AnyFlatSpec
import testkit.Eventually.eventually
import xmpp.{IncomingChat, XmppAccount, XmppLink}

import java.nio.file.Files
import java.util.concurrent.ConcurrentLinkedQueue
import scala.jdk.CollectionConverters.*

/** F_0013: the whole program with an XMPP user, over a link in memory. */
class KeryxXmppTest extends AnyFlatSpec:

  /** @param onStart runs when the link is started */
  private final class FakeLink(onStart: () => Unit = () => ()) extends XmppLink:
    private val out = ConcurrentLinkedQueue[(String, String)]()
    @volatile private var handler: IncomingChat => Unit = _ => ()
    @volatile var stopped = false

    def sent: Seq[(String, String)]                  = out.asScala.toSeq
    def receive(message: IncomingChat): Unit         = handler(message)
    def start(onMessage: IncomingChat => Unit): Unit =
      onStart()
      handler = onMessage
    def stop(): Unit                                 = stopped = true
    def send(to: String, text: String): DeliveryOutcome =
      out.add((to, text))
      DeliveryOutcome.Sent(Some(s"m${out.size}"))

  private val secrets: SecretStore = name => Map("xmpp" -> "pw", "bot" -> "TOKEN").get(name)

  /** An XMPP user and an MCP one, with more settings if a test needs them. */
  private def config(more: String = ""): KeryxConfig =
    val text =
      s"""keryx {
         |  store.path = "test.db"
         |  access.default = ["*"]
         |  xmpp { jid = "keryx@example.org", password-secret = "xmpp" }
         |  $more
         |  users {
         |    agent { channels = ["mcp"], token-sha256 = "${TokenAuth.sha256Hex("agent-token")}" }
         |    owner { channels = ["xmpp:Owner@Example.org"] }
         |  }
         |}""".stripMargin
    ConfigLoader.parse(text, Files.createTempDirectory("keryx-app"))
      .fold(es => fail(es.mkString("\n")), identity).copy(http = HttpSettings("127.0.0.1", 0))

  "Keryx" should "relay between an MCP client and an XMPP user, both ways" in {
    val link    = FakeLink()
    var account = Option.empty[XmppAccount]
    val keryx   = Keryx.start(config(), secrets, openXmpp = a => { account = Some(a); link })
    try
      assert(account.contains(XmppAccount("keryx@example.org", "pw")))
      val agent = McpTestClient(keryx.httpPort, Some("agent-token"))
      val short = agent.call("send", Map("to" -> "owner", "text" -> "ready?"))._1.stripPrefix("accepted ")
      assert(eventually()(link.sent.nonEmpty))
      assert(link.sent == Seq("owner@example.org" -> s"$short agent: ready?"))

      // A reply finds its message only once the delivery, with the ID the link gave it, is stored.
      assert(eventually()(agent.call("mailbox", Map.empty)._1.contains(s"$short delivered to owner via xmpp")))
      link.receive(IncomingChat("owner@example.org", "yes", Some("m1")))
      // Not always the last: the message's status may overtake it.
      assert(link.sent.exists(_._2.matches("keryx: accepted #[0-9a-f]{4} for agent")))
      assert(eventually()(agent.call("mailbox", Map.empty)._1.contains(s"\"in_reply_to\":\"$short\"")))
      assert(!link.stopped)
    finally keryx.stop()
    assert(link.stopped)
  }

  it should "stop polling Telegram when a later step of its start fails (F_0054)" in {
    val telegram = FakeBotApi()
    telegram.start()
    try
      val link = FakeLink { () =>
        assert(eventually()(telegram.polls > 0))
        throw IllegalStateException("no link, as the test asked")
      }
      intercept[IllegalStateException](Keryx.start(config("""telegram.bot-token-secret = "bot" """), secrets,
                                                   telegramAddress = telegram.address, openXmpp = _ => link))
      val polls = telegram.polls
      Thread.sleep(700) // three more polls, if it went on
      assert(telegram.polls == polls)
    finally telegram.stop()
  }
