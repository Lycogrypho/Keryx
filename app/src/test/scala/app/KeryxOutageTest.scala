package it.grypho.scala.keryx
package app

import core.SecretStore
import engine.{EngineSettings, LimitSettings}
import http.TokenAuth
import org.scalatest.flatspec.AnyFlatSpec
import testkit.Eventually

import java.nio.file.Files
import scala.concurrent.duration.*

/** F_0044, F_0016: the whole program while Telegram cannot be reached, and after it comes back. */
class KeryxOutageTest extends AnyFlatSpec:

  private val secrets: SecretStore = name => Option.when(name == "bot")("TOKEN")

  /** One round is two attempts, which open the breaker; the next rounds come quickly. */
  private val impatient = EngineSettings(attemptsPerChannel = 2, backoff = 10.millis, breakerThreshold = 2,
                                         breakerOpenFor = 100.millis, retryInterval = 300.millis, tick = 50.millis)

  private def config: KeryxConfig =
    val text =
      s"""keryx {
         |  store.path = "test.db"
         |  admin = "agent"
         |  access.default = ["*"]
         |  telegram.bot-token-secret = "bot"
         |  users {
         |    agent { channels = ["mcp"], token-sha256 = "${TokenAuth.sha256Hex("agent-token")}" }
         |    owner { channels = ["telegram:42"] }
         |  }
         |}""".stripMargin
    ConfigLoader.parse(text, Files.createTempDirectory("keryx-app")).fold(es => fail(es.mkString("\n")), identity)
      .copy(http = HttpSettings("127.0.0.1", 0), engine = impatient, limits = LimitSettings(ipPerMinute = 1_000_000))

  /** Waits long enough for refused connections, which take seconds on Windows. */
  private def eventually(condition: => Boolean): Unit = assert(Eventually.eventually()(condition))

  "Keryx" should "defer a message while Telegram is unreachable, then deliver it once and tell the sender and the admin both" in {
    val telegram = FakeBotApi()
    val keryx    = Keryx.start(config, secrets, telegramAddress = telegram.address)
    try
      val agent = McpTestClient(keryx.httpPort, Some("agent-token"))
      def statuses: Seq[String] = ujson.read(agent.call("mailbox", Map.empty)._1)("items").arr.map(_("text").str).toSeq
      val (accepted, isError) = agent.call("send", Map("to" -> "owner", "text" -> "backup finished"))
      assert(!isError, accepted)
      val short     = accepted.stripPrefix("accepted ")
      val deferred  = s"$short not delivered yet to owner; retrying until"
      val delivered = s"$short delivered to owner via telegram"

      eventually(statuses.exists(_.startsWith(deferred)))
      eventually(statuses.exists(_.startsWith("telegram is not working as of ")))
      assert(!statuses.contains(delivered))

      telegram.start()
      eventually(statuses.contains(delivered))
      eventually(statuses.exists(_.startsWith("telegram works again as of ")))

      Thread.sleep(1_000) // several more rounds: neither the message nor a status may come again
      val (path, body) = telegram.sent match
        case Seq(one) => one
        case other    => fail(s"expected one message, got $other")
      assert(path == "/botTOKEN/sendMessage")
      assert(ujson.read(body)("chat_id").num == 42)
      assert(ujson.read(body)("text").str.contains("backup finished"))
      assert(statuses.count(_.startsWith(deferred)) == 1)
      assert(statuses.count(_ == delivered) == 1)
    finally
      keryx.stop()
      telegram.stop()
  }
