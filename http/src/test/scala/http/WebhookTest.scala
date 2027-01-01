package it.grypho.scala.keryx
package http

import com.sun.net.httpserver.{HttpExchange, HttpServer as Receiver}
import core.*
import core.DeliveryOutcome.*
import org.scalatest.flatspec.AnyFlatSpec
import testkit.{CountingIds, ManualClock}

import java.net.{InetSocketAddress, ServerSocket}
import java.nio.charset.StandardCharsets.UTF_8
import scala.collection.mutable
import scala.concurrent.duration.*

/** F_0019: a program is called at its URL, with a signature it can verify (DN11). */
class WebhookTest extends AnyFlatSpec:

  private def alias(s: String): UserAlias = UserAlias.parse(s).fold(e => fail(e), identity)

  private val secret = WebhookSecret.parse("whsec_MfKQ9r8GKYqrTwjUPD8ILPZIo2LaLaSw").fold(e => fail(e), identity)
  private val item   = MailboxItem(CountingIds.id(2), alias("anna"), false, ChannelKind.Telegram, Timestamp.ofEpochMilli(0),
                                   MessageKind.Message, Body.text("κῆρυξ"), Some(CountingIds.id(1)))

  /** Runs a receiver that answers as told, and gives its port. */
  private def receiving(answer: HttpExchange => Unit)(test: Int => Unit): Unit =
    val receiver = Receiver.create(InetSocketAddress("127.0.0.1", 0), 0)
    receiver.createContext("/", { x => try answer(x) finally x.close() })
    receiver.start()
    try test(receiver.getAddress.getPort) finally receiver.stop(0)

  private def send(url: String, timeout: FiniteDuration = 5.seconds): DeliveryOutcome =
    WebhookAdapter(_ => Some(secret), ManualClock(1_614_265_330_999L), timeout).send(ChannelIdentity(ChannelKind.Webhook, url), item)

  "a signature" should "be the one of the scheme's own test vector" in {
    assert(secret.sign("msg_p5jXN8AQM9LWM0D4loKWxJek", 1614265330, """{"test": 2432232314}""") ==
      "v1,g0hM9SsE+OTPJTGt/tmIKtSyZlE3uFJELVlNIOLJ1OE=")
  }

  "a secret" should "be 24 to 64 bytes in Base64, and never be shown" in {
    assert(WebhookSecret.parse("MfKQ9r8GKYqrTwjUPD8ILPZIo2LaLaSw").map(_.sign("a", 1, "b")) == Right(secret.sign("a", 1, "b")))
    for bad <- Seq("", "password", "not base64 at all, but long enough", "A" * 28, "A" * 92) do
      assert(WebhookSecret.parse(bad).left.exists(e => bad.isEmpty || !e.contains(bad)), bad)
    assert(!secret.toString.contains("MfKQ"))
  }

  "a URL" should "use https, or http to this machine only" in {
    val good = Seq("https://example.org/hook?key=1", "HTTPS://example.org", "http://localhost:9090/in", "http://127.0.0.1/",
                   "http://127.1.2.3/", "http://[::1]:9090/in")
    val bad  = Seq("http://example.org/", "http://192.168.1.10/", "http://[2001:db8::1]/", "http://localhost.example.org/",
                   "ftp://example.org/", "example.org/hook", "https:///hook", "https://user:pw@example.org/",
                   "https://example.org/#part", "https://example.org:70000/", "https://example.org:0/", "https://exa mple.org", "")
    good.foreach(u => assert(WebhookAdapter.parseUrl(u) == Right(u)))
    bad.foreach(u => assert(WebhookAdapter.parseUrl(u).isLeft, u))
  }

  "a call" should "carry the item as the web API writes it, with its ID, its time and a valid signature" in {
    val seen = mutable.Buffer.empty[(String, String, Map[String, String], String)]
    receiving { x =>
      val names = Seq("Content-Type", "webhook-id", "webhook-timestamp", "webhook-signature")
      seen += ((x.getRequestMethod, x.getRequestURI.toString, names.map(n => n -> x.getRequestHeaders.getFirst(n)).toMap,
                String(x.getRequestBody.readAllBytes, UTF_8)))
      x.sendResponseHeaders(204, -1)
    } { port =>
      assert(send(s"http://127.0.0.1:$port/in?key=1") == Sent())
      val id   = CountingIds.id(2).value
      val body = s"""{"id":"$id","short":"#0002","from":"anna","verified":false,"channel":"telegram",""" +
        """"received":"1970-01-01T00:00:00Z","kind":"message","text":"κῆρυξ","in_reply_to":"#0001"}"""
      assert(seen.toSeq == Seq(("POST", "/in?key=1",
        Map("Content-Type" -> "application/json", "webhook-id" -> id, "webhook-timestamp" -> "1614265330",
            "webhook-signature" -> secret.sign(id, 1614265330, body)), body)))
    }
  }

  it should "follow no redirect" in {
    val paths = mutable.Buffer.empty[String]
    receiving { x =>
      paths += x.getRequestURI.getPath
      x.getResponseHeaders.set("Location", "/elsewhere")
      x.sendResponseHeaders(307, -1)
    } { port =>
      assert(send(s"http://127.0.0.1:$port/in") == Permanent("HTTP 307: redirects are not followed"))
      assert(paths.toSeq == Seq("/in"))
    }
  }

  it should "not wait for the end of an answer" in {
    receiving { x =>
      x.sendResponseHeaders(200, 0)
      x.getResponseBody.write(1)
      x.getResponseBody.flush()
      Thread.sleep(3000)
    } { port =>
      val start = System.nanoTime
      assert(send(s"http://127.0.0.1:$port/") == Sent())
      assert((System.nanoTime - start).nanos < 2.seconds)
    }
  }

  "a failure" should "be told by what retrying can do about it, without the URL" in {
    assert(WebhookAdapter.outcome(503, Some("7")) == Transient("HTTP 503", Some(7.seconds)))
    assert(WebhookAdapter.outcome(429, Some("Fri, 01 Jan 2027 00:00:00 GMT")) == Transient("HTTP 429", None))
    assert(WebhookAdapter.outcome(404, None) == Permanent("HTTP 404"))
    receiving(_ => Thread.sleep(4000)) { port =>
      // Long enough to connect on a busy machine: until then the failure is another one.
      assert(send(s"http://127.0.0.1:$port/", timeout = 2.seconds) == Ambiguous("no answer from the webhook in time"))
    }
    val free = ServerSocket(0)
    val port = free.getLocalPort
    free.close()
    assert(send(s"http://127.0.0.1:$port/") == Transient("cannot connect to the webhook", None))
  }
