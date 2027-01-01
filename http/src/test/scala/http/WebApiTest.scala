package it.grypho.scala.keryx
package http

import core.*
import org.scalatest.flatspec.AnyFlatSpec
import testkit.CountingIds

import java.io.{BufferedReader, ByteArrayInputStream, InputStreamReader}
import java.net.{Socket, URI}
import java.net.http.{HttpClient, HttpRequest, HttpResponse}
import java.nio.charset.StandardCharsets.UTF_8
import scala.collection.mutable
import scala.util.Try

/** F_0038: the web API over Jetty, with the authentication filter in front (DN11). */
class WebApiTest extends AnyFlatSpec:

  private def alias(s: String): UserAlias = UserAlias.parse(s).fold(e => fail(e), identity)

  private val script = alias("script")
  private val agent  = alias("agent")
  private val client = HttpClient.newHttpClient()

  /** A relay that records the calls and answers from fixed data. */
  private final class FakeRelay(answer: => Either[String, MessageId] = Right(CountingIds.id(1)),
                                items: Seq[MailboxItem] = Nil) extends Relay:
    val sent  = mutable.Buffer.empty[(UserAlias, ChannelKind, String, Option[ChannelKind], String, Option[MessageId])]
    val asked = mutable.Buffer.empty[(UserAlias, ChannelKind, Int)]
    val acked = mutable.Buffer.empty[(UserAlias, ChannelKind, Seq[MessageId])]
    def send(sender: UserAlias, origin: ChannelKind, to: String, via: Option[ChannelKind], text: String,
             inReplyTo: Option[MessageId]): Either[String, MessageId] =
      sent += ((sender, origin, to, via, text, inReplyTo))
      answer
    def original(reader: UserAlias, channel: ChannelKind, ref: String): Option[Original] = None
    def recipients(sender: UserAlias): Seq[UserAlias] = Seq(agent)
    def groups(sender: UserAlias): Seq[UserAlias] = Seq(alias("team"))
    def mailbox(who: UserAlias, channel: ChannelKind, max: Int): Seq[MailboxItem] =
      asked += ((who, channel, max))
      items.take(max)
    def acknowledge(who: UserAlias, channel: ChannelKind, ids: Seq[MessageId]): Int =
      acked += ((who, channel, ids))
      ids.size

  private object NoLimits extends ClientLimits:
    def admit(ip: String): Admission = Admission.Allowed
    def failed(ip: String): Unit     = ()
    def succeeded(ip: String): Unit  = ()
    def ignored(what: String): Unit  = ()

  /** Calls the API as a user: `all`, `send` and `read` are the script's tokens by scope, `mcp` is another user's.
   *  A chunked request does not say its length beforehand. */
  private final class Calls(port: Int):

    /** Sends a POST whose body of `length` bytes comes only after a while, then a GET on the same connection, and
     *  gives every line received. */
    def lateBody(path: String, token: String, length: Int): Seq[String] =
      val socket = Socket("127.0.0.1", port)
      def write(text: String): Unit = socket.getOutputStream.write(text.getBytes(UTF_8))
      def head(method: String, more: String) =
        s"$method $path HTTP/1.1\r\nHost: 127.0.0.1\r\nAuthorization: Bearer $token\r\n$more\r\n"
      try
        socket.setSoTimeout(5000)
        write(head("POST", s"Content-Length: $length\r\n"))
        Thread.sleep(200)
        // Writing may fail on a connection that was announced as closed: what was received tells.
        Try(write("x" * length + head("GET", "Connection: close\r\n")))
        val in = BufferedReader(InputStreamReader(socket.getInputStream, UTF_8))
        Iterator.continually(Try(in.readLine).getOrElse(null)).takeWhile(_ != null).toSeq
      finally socket.close()

    /** Sends a request line no client library would, and gives every line received. */
    def raw(line: String): Seq[String] =
      val socket = Socket("127.0.0.1", port)
      try
        socket.setSoTimeout(5000)
        socket.getOutputStream.write(
          s"$line HTTP/1.1\r\nHost: 127.0.0.1\r\nAuthorization: Bearer all\r\nConnection: close\r\n\r\n".getBytes(UTF_8))
        val in = BufferedReader(InputStreamReader(socket.getInputStream, UTF_8))
        Iterator.continually(Try(in.readLine).getOrElse(null)).takeWhile(_ != null).toSeq
      finally socket.close()

    def apply(method: String, path: String, body: String = "", token: Option[String] = Some("all"),
              chunked: Boolean = false): (Int, String) =
      val publisher =
        if body.isEmpty then HttpRequest.BodyPublishers.noBody
        else if chunked then HttpRequest.BodyPublishers.ofInputStream(() => ByteArrayInputStream(body.getBytes(UTF_8)))
        else HttpRequest.BodyPublishers.ofString(body)
      val request = HttpRequest.newBuilder(URI.create(s"http://127.0.0.1:$port$path")).method(method, publisher)
      token.foreach(t => request.header("Authorization", s"Bearer $t"))
      val r = client.send(request.build(), HttpResponse.BodyHandlers.ofString())
      (r.statusCode, r.body)

  private def serving(relay: Relay)(test: Calls => Unit): Unit =
    val auth = TokenAuth(Map("all" -> Caller(script), "send" -> Caller(script, Some(TokenScope.Send)),
                             "read" -> Caller(script, Some(TokenScope.Read)), "mcp" -> Caller(agent))
      .map((token, caller) => TokenAuth.sha256Hex(token) -> caller))
    val api    = WebApi(relay, _ == script, maxRequestBytes = 1000)
    val server = HttpServer("127.0.0.1", 0, AuthFilter(auth, NoLimits, open = Set(WebApi.DocsPath)),
                            Seq(WebApi.Path -> api.servlet, WebApi.DocsPath -> api.docs("1.2.3")))
    server.start()
    try test(Calls(server.port)) finally server.stop()

  private val Messages = "/api/v1/messages"

  "sending" should "relay the message from the api channel, and answer 202 with its IDs" in {
    val relay = FakeRelay()
    serving(relay) { call =>
      assert(call("POST", Messages, """{"to":"agent","text":"hi"}""") ==
        (202, s"""{"id":"${CountingIds.id(1).value}","short":"#0001"}"""))
      call("POST", Messages, s"""{"to":"agent","text":"κῆρυξ","via":"xmpp","reply_to":"${CountingIds.id(7).value}"}""")
      assert(relay.sent.toSeq == Seq(
        (script, ChannelKind.Api, "agent", None, "hi", None),
        (script, ChannelKind.Api, "agent", Some(ChannelKind.Xmpp), "κῆρυξ", Some(CountingIds.id(7)))))
    }
  }

  it should "answer 422 with the reason when Keryx does not accept the message" in {
    serving(FakeRelay(answer = Left("empty message")))(call =>
      assert(call("POST", Messages, """{"to":"agent","text":" "}""") == (422, """{"error":"empty message"}""")))
  }

  it should "answer 400 to a malformed request, 413 to one that is too long, and relay nothing" in {
    val relay = FakeRelay()
    serving(relay) { call =>
      for bad <- Seq("{", "{}", """{"to":"agent","text":5}""", """{"to":"agent","text":null}""",
                     """{"to":"agent","text":"x","cc":"y"}""",
                     """{"to":"agent","text":"x","via":"fax"}""", """{"to":"agent","text":"x","reply_to":"#0007"}""") do
        val (status, body) = call("POST", Messages, bad)
        assert(status == 400 && body.startsWith("""{"error":""""), s"$bad: $status $body")
      val long = s"""{"to":"agent","text":"${"x" * 1000}"}"""
      for (status, body) <- Seq(call("POST", Messages, long), call("POST", Messages, long, chunked = true)) do
        assert(status == 413 && body.startsWith("""{"error":"""") && body.contains("1000 bytes"), body)
      assert(relay.sent.isEmpty)
    }
  }

  it should "answer 400 to a request that cannot be read, as a fault of the caller (F_0073)" in {
    val relay = FakeRelay()
    serving(relay) { call =>
      assert(call("POST", Messages, s"""{"to":${"[" * 900}""")._1 == 400)
      for query <- Seq("max=%zz", "max=5&x=%", "max=%FF") do
        val answer = call.raw(s"GET /api/v1/mailbox?$query")
        assert(answer.headOption.exists(_.contains(" 400")) && !answer.exists(_.contains("<html>")), s"$query: $answer")
      assert(relay.sent.isEmpty)
    }
  }

  it should "not show a fault of Keryx's own" in {
    serving(FakeRelay(answer = throw IllegalStateException("secret detail")))(call =>
      assert(call("POST", Messages, """{"to":"agent","text":"x"}""") == (500, """{"error":"internal error"}""")))
  }

  "the recipients" should "be listed with the groups" in {
    serving(FakeRelay())(call =>
      assert(call("GET", "/api/v1/recipients") == (200, """{"recipients":["agent"],"groups":["team"]}""")))
  }

  "the mailbox" should "be the api channel's, with its items as records, saying whether more wait" in {
    def item(n: Int, kind: MessageKind, re: Option[MessageId]) =
      MailboxItem(CountingIds.id(n), agent, false, ChannelKind.Mcp, Timestamp.ofEpochMilli(0), kind, Body.text(s"m$n"), re)
    val relay = FakeRelay(items = Seq(item(2, MessageKind.Message, Some(CountingIds.id(1))), item(3, MessageKind.Status, None)))
    serving(relay) { call =>
      assert(call("GET", "/api/v1/mailbox?max=1") == (200,
        s"""{"items":[{"id":"${CountingIds.id(2).value}","short":"#0002","from":"agent","verified":false,"channel":"mcp",""" +
          """"received":"1970-01-01T00:00:00Z","kind":"message","text":"m2","in_reply_to":"#0001"}],"more":true}"""))
      val (_, all) = call("GET", "/api/v1/mailbox")
      assert(all.contains(""""kind":"status","text":"m3"}""") && all.endsWith(""""more":false}"""), all)
      assert(relay.asked.toSeq == Seq((script, ChannelKind.Api, 2), (script, ChannelKind.Api, 21)))
      for bad <- Seq("0", "101", "x") do assert(call("GET", s"/api/v1/mailbox?max=$bad")._1 == 400, bad)
    }
  }

  "acknowledging" should "remove the given items, ignoring malformed IDs" in {
    val relay = FakeRelay()
    serving(relay) { call =>
      assert(call("POST", "/api/v1/mailbox/ack", s"""{"ids":["${CountingIds.id(1).value}","nope"]}""") ==
        (200, """{"acknowledged":1}"""))
      assert(relay.acked.toSeq == Seq((script, ChannelKind.Api, Seq(CountingIds.id(1)))))
    }
  }

  "a caller" should "need a token, an api channel, and the operation's scope" in {
    val relay = FakeRelay()
    serving(relay) { call =>
      val operations = Seq(("POST", Messages, """{"to":"agent","text":"x"}"""), ("GET", "/api/v1/recipients", ""),
                           ("GET", "/api/v1/mailbox", ""), ("POST", "/api/v1/mailbox/ack", """{"ids":[]}"""))
      def statuses(token: Option[String]) = operations.map((method, path, body) => call(method, path, body, token)._1)
      assert(statuses(None) == Seq(401, 401, 401, 401))
      assert(statuses(Some("wrong")) == Seq(401, 401, 401, 401))
      assert(statuses(Some("mcp")) == Seq(403, 403, 403, 403))
      assert(relay.sent.isEmpty)
      assert(statuses(Some("send")) == Seq(202, 200, 403, 403))
      assert(statuses(Some("read")) == Seq(403, 403, 200, 200))
      assert(call("GET", "/api/v1/mailbox", token = Some("send"))._2 == s"""{"error":"${TokenScope.Read.refusal}"}""")
    }
  }

  "a request refused without its body" should "leave the connection usable, even if the body comes late" in {
    serving(FakeRelay()) { call =>
      for (token, status) <- Seq("wrong" -> "401", "read" -> "403") do
        val lines = call.lateBody(Messages, token, length = 30)
        // The second answer's head follows the first one's body on the same line.
        assert("HTTP/1\\.1 ".r.findAllIn(lines.mkString("\n")).size == 2 && lines.head.contains(status), lines)
    }
  }

  it should "be told that the connection closes when the body is too long to read" in {
    serving(FakeRelay()) { call =>
      val sent = call.lateBody(Messages, "wrong", length = AuthFilter.MaxDiscarded + 1)
      // The reset that follows may take the answer with it; an answer that arrives announces the close.
      assert(sent.isEmpty || (sent.head.contains("401") && sent.exists(_.equalsIgnoreCase("Connection: close"))), sent)
    }
  }

  "the documentation" should "be open, describe every operation, and open nothing else" in {
    serving(FakeRelay()) { call =>
      val (status, yaml) = call("GET", "/docs/docs.yaml", token = None)
      assert(status == 200)
      for part <- Seq("version: 1.2.3", "/api/v1/messages:", "/api/v1/recipients:", "/api/v1/mailbox:", "/api/v1/mailbox/ack:",
                      "reply_to:", "in_reply_to:", "scheme: bearer") do assert(yaml.contains(part), part)
      val (page, html) = call("GET", "/docs/", token = None)
      assert(page == 200 && html.contains("swagger-ui"), page)
      assert(call("GET", "/docs/swagger-ui-bundle.js", token = None)._1 == 200)
      for path <- Seq("/api/v1/recipients", "/docs/../api/v1/recipients", "/docs/%2e%2e/api/v1/recipients", "/docsx") do
        assert(call("GET", path, token = None)._1 >= 400, path)
    }
  }

  "an unknown path" should "be a 404" in {
    serving(FakeRelay())(call => assert(call("GET", "/api/v1/nothing")._1 == 404))
  }
