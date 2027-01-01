package it.grypho.scala.keryx
package app

import core.SecretStore
import engine.LimitSettings
import http.{TokenAuth, WebhookSecret}
import org.scalatest.flatspec.AnyFlatSpec
import testkit.{Eventually, Keystores}

import java.net.URI
import java.net.http.{HttpClient, HttpRequest, HttpResponse}
import java.nio.file.Files

/** F_0036: the whole program, wired as `main` wires it, on a temporary SQLite file and a free port. */
class KeryxTest extends AnyFlatSpec:

  private val noSecrets: SecretStore = _ => None

  /** Lets the tests ask for a mailbox as often as they like. */
  private val limits = LimitSettings(ipPerMinute = 1_000_000)

  private def configIn(dir: java.nio.file.Path): KeryxConfig =
    val text =
      s"""keryx {
         |  store.path = "test.db"
         |  access.default = ["*"]
         |  users {
         |    agent { channels = ["mcp"], token-sha256 = "${TokenAuth.sha256Hex("agent-token")}" }
         |    other { channels = ["mcp"], token-sha256 = "${TokenAuth.sha256Hex("other-token")}" }
         |  }
         |}""".stripMargin
    ConfigLoader.parse(text, dir).fold(es => fail(es.mkString("\n")), identity)
      .copy(http = HttpSettings("127.0.0.1", 0), limits = limits)

  private def eventually(condition: => Boolean): Unit = assert(Eventually.eventually()(condition))

  "Keryx" should "relay an MCP message into the recipient's mailbox, tell the sender, and stop cleanly" in {
    val dir   = Files.createTempDirectory("keryx-app")
    val keryx = Keryx.start(configIn(dir), noSecrets)
    try
      val agent = McpTestClient(keryx.httpPort, Some("agent-token"))
      val other = McpTestClient(keryx.httpPort, Some("other-token"))
      val (accepted, isError) = agent.call("send", Map("to" -> "other", "text" -> "hello"))
      assert(!isError, accepted)
      assert(accepted.matches("accepted #[0-9a-f]{4}"))
      eventually(other.call("mailbox", Map.empty)._1.contains("\"hello\""))
      eventually(agent.call("mailbox", Map.empty)._1.contains("stored for other"))
      assert(Files.exists(dir.resolve("test.db")))
    finally
      val stopping = Thread.ofVirtual().start(() => keryx.stop())
      stopping.join(10_000)
      assert(!stopping.isAlive, "stop() did not return")
  }

  it should "tell the sender which of its messages is answered" in {
    val keryx = Keryx.start(configIn(Files.createTempDirectory("keryx-app")), noSecrets)
    try
      val agent = McpTestClient(keryx.httpPort, Some("agent-token"))
      val other = McpTestClient(keryx.httpPort, Some("other-token"))
      val short = agent.call("send", Map("to" -> "other", "text" -> "ready?"))._1.stripPrefix("accepted ")
      val id    = "\"id\":\"([0-9a-f]{32})\"".r
      eventually(other.call("mailbox", Map.empty)._1.contains("ready?"))
      val asked = id.findFirstMatchIn(other.call("mailbox", Map.empty)._1).map(_.group(1)).getOrElse(fail("no id"))
      val (answer, isError) = other.call("send", Map("to" -> "agent", "text" -> "yes", "reply_to" -> asked))
      assert(!isError, answer)
      eventually(agent.call("mailbox", Map.empty)._1.contains(s"\"in_reply_to\":\"$short\""))
      assert(agent.call("send", Map("to" -> "other", "text" -> "x", "reply_to" -> asked))._2)
    finally keryx.stop()
  }

  it should "relay a message to a group's other members, and tell the sender how many got it" in {
    val dir    = Files.createTempDirectory("keryx-app")
    val config = ConfigLoader.parse(
      s"""keryx {
         |  store.path = "test.db"
         |  access.default = ["*"]
         |  groups { team = ["agent", "other", "third"] }
         |  users {
         |    agent { channels = ["mcp"], token-sha256 = "${TokenAuth.sha256Hex("agent-token")}" }
         |    other { channels = ["mcp"], token-sha256 = "${TokenAuth.sha256Hex("other-token")}" }
         |    third { channels = ["mcp"], token-sha256 = "${TokenAuth.sha256Hex("third-token")}" }
         |  }
         |}""".stripMargin, dir).fold(es => fail(es.mkString("\n")), identity)
    val keryx = Keryx.start(config.copy(http = HttpSettings("127.0.0.1", 0), limits = limits), noSecrets)
    try
      val agent = McpTestClient(keryx.httpPort, Some("agent-token"))
      val (accepted, isError) = agent.call("send", Map("to" -> "team", "text" -> "meeting at ten"))
      assert(!isError, accepted)
      for token <- Seq("other-token", "third-token") do
        eventually(McpTestClient(keryx.httpPort, Some(token)).call("mailbox", Map.empty)._1.contains("meeting at ten"))
      eventually(agent.call("mailbox", Map.empty)._1.contains("delivered to 2 of 2 in team"))
      assert(!agent.call("mailbox", Map.empty)._1.contains("meeting at ten"))
    finally keryx.stop()
  }

  it should "serve MCP over HTTPS when it has a keystore" in {
    val dir      = Files.createTempDirectory("keryx-app")
    val keystore = Keystores.selfSigned(dir.resolve("keryx.p12"))
    val secrets: SecretStore = name => Option.when(name == "tls")(Keystores.Password)
    val config   = configIn(dir).copy(http = HttpSettings("127.0.0.1", 0, Some(TlsSettings(keystore, "tls"))))
    val keryx    = Keryx.start(config, secrets)
    try
      val agent = McpTestClient(keryx.httpPort, Some("agent-token"), Some(Keystores.trusting(keystore)))
      assert(agent.call("recipients", Map.empty)._1.contains("other"))
    finally keryx.stop()
  }

  it should "serve the web API to a user with the api channel, apart from that user's MCP mailbox" in {
    val hashes = Map("script" -> "script-token", "agent" -> "agent-token").map((u, t) => u -> TokenAuth.sha256Hex(t))
    val config = ConfigLoader.parse(
      s"""keryx {
         |  store.path = "test.db"
         |  access.default = ["*"]
         |  users {
         |    script { channels = ["api", "mcp"], token-sha256 = "${hashes("script")}" }
         |    agent { channels = ["mcp"], token-sha256 = "${hashes("agent")}" }
         |  }
         |}""".stripMargin, Files.createTempDirectory("keryx-app")).fold(es => fail(es.mkString("\n")), identity)
    val keryx  = Keryx.start(config.copy(http = HttpSettings("127.0.0.1", 0), limits = limits), noSecrets)
    val client = HttpClient.newHttpClient()
    def http(path: String, token: String, post: Option[String] = None): (Int, String) =
      val request = HttpRequest.newBuilder(URI.create(s"http://127.0.0.1:${keryx.httpPort}$path"))
        .header("Authorization", s"Bearer $token")
      post.foreach(body => request.POST(HttpRequest.BodyPublishers.ofString(body)))
      val r = client.send(request.build(), HttpResponse.BodyHandlers.ofString())
      (r.statusCode, r.body)
    try
      val agent  = McpTestClient(keryx.httpPort, Some("agent-token"))
      val script = McpTestClient(keryx.httpPort, Some("script-token"))
      assert(http("/api/v1/messages", "script-token", Some("""{"to":"agent","text":"built"}"""))._1 == 202)
      eventually(agent.call("mailbox", Map.empty)._1.contains("\"built\""))
      eventually(http("/api/v1/mailbox", "script-token")._2.contains("stored for agent via mcp"))
      assert(!agent.call("send", Map("to" -> "script", "text" -> "thanks"))._2)
      eventually(http("/api/v1/mailbox", "script-token")._2.contains("\"thanks\""))
      assert(!script.call("mailbox", Map.empty)._1.contains("thanks"))
      assert(http("/api/v1/mailbox", "agent-token")._1 == 403)
      assert(http("/docs/", "script-token")._1 == 404)
    finally keryx.stop()
  }

  it should "call a program's webhook, which answers through the web API" in {
    val key      = "whsec_MfKQ9r8GKYqrTwjUPD8ILPZIo2LaLaSw"
    val secret   = WebhookSecret.parse(key).fold(e => fail(e), identity)
    val calls    = java.util.concurrent.LinkedBlockingQueue[(String, Boolean)]()
    val receiver = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1", 0), 0)
    receiver.createContext("/", { x =>
      val body    = String(x.getRequestBody.readAllBytes, java.nio.charset.StandardCharsets.UTF_8)
      def head(n: String) = x.getRequestHeaders.getFirst(n)
      calls.add((body, head("webhook-signature") == secret.sign(head("webhook-id"), head("webhook-timestamp").toLong, body)))
      x.sendResponseHeaders(204, -1)
      x.close()
    })
    receiver.start()
    val config = ConfigLoader.parse(
      s"""keryx {
         |  store.path = "test.db"
         |  access.default = ["*"]
         |  users {
         |    program {
         |      channels = ["webhook:http://127.0.0.1:${receiver.getAddress.getPort}/in", "api"]
         |      webhook-secret = "hook", token-sha256 = "${TokenAuth.sha256Hex("program-token")}"
         |    }
         |    agent { channels = ["mcp"], token-sha256 = "${TokenAuth.sha256Hex("agent-token")}" }
         |  }
         |}""".stripMargin, Files.createTempDirectory("keryx-app")).fold(es => fail(es.mkString("\n")), identity)
    val keryx = Keryx.start(config.copy(http = HttpSettings("127.0.0.1", 0), limits = limits),
                            name => Option.when(name == "hook")(key))
    try
      val agent = McpTestClient(keryx.httpPort, Some("agent-token"))
      assert(!agent.call("send", Map("to" -> "program", "text" -> "ready?"))._2)
      val (body, signed) = Option(calls.poll(10, java.util.concurrent.TimeUnit.SECONDS)).getOrElse(fail("not called"))
      assert(signed && body.contains("\"from\":\"agent\"") && body.contains("\"text\":\"ready?\""), body)
      eventually(agent.call("mailbox", Map.empty)._1.contains("delivered to program via webhook"))
      val id     = "\"id\":\"([0-9a-f]{32})\"".r.findFirstMatchIn(body).map(_.group(1)).getOrElse(fail("no id"))
      val answer = HttpRequest.newBuilder(URI.create(s"http://127.0.0.1:${keryx.httpPort}/api/v1/messages"))
        .header("Authorization", "Bearer program-token")
        .POST(HttpRequest.BodyPublishers.ofString(s"""{"to":"agent","text":"yes","reply_to":"$id"}""")).build()
      assert(HttpClient.newHttpClient().send(answer, HttpResponse.BodyHandlers.ofString()).statusCode == 202)
      eventually(agent.call("mailbox", Map.empty)._1.contains("\"yes\""))
    finally
      keryx.stop()
      receiver.stop(0)
  }

  it should "refuse an MCP client without a token" in {
    val keryx = Keryx.start(configIn(Files.createTempDirectory("keryx-app")), noSecrets)
    try assert(McpTestClient(keryx.httpPort, None).rpc("tools/list", Map.empty)._1 == 401)
    finally keryx.stop()
  }
