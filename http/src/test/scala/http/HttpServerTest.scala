package it.grypho.scala.keryx
package http

import core.*
import jakarta.servlet.http.{HttpServlet, HttpServletRequest, HttpServletResponse}
import org.scalatest.flatspec.AnyFlatSpec
import testkit.Keystores

import java.io.IOException
import java.net.URI
import java.net.http.{HttpClient, HttpRequest, HttpResponse}
import java.nio.file.{Files, Path}
import scala.collection.mutable
import scala.jdk.OptionConverters.*
import scala.util.Using

/** F_0010: Jetty with the authentication filter in front of every servlet (DN4, DN8, DN11). */
class HttpServerTest extends AnyFlatSpec:

  private def alias(s: String): UserAlias = UserAlias.parse(s).fold(e => fail(e), identity)

  /** Limits that answer as told and record what the filter reported. */
  private final class FakeLimits(var admission: Admission = Admission.Allowed) extends ClientLimits:
    val events = mutable.Buffer.empty[String]
    def admit(ip: String): Admission           = synchronized { events += s"admit $ip"; admission }
    def failed(ip: String): Unit              = synchronized(events += s"failed $ip")
    def succeeded(ip: String): Unit           = synchronized(events += s"succeeded $ip")
    def ignored(what: String): Unit           = synchronized(events += s"ignored $what")

  /** Answers with the authenticated user's alias. */
  private final class WhoAmI extends HttpServlet:
    override def doGet(req: HttpServletRequest, resp: HttpServletResponse): Unit =
      resp.setContentType("text/plain")
      resp.getWriter.print(AuthFilter.caller(req).fold("nobody")(_.user.value))

  private val auth   = TokenAuth(Map(TokenAuth.sha256Hex("secret-a") -> Caller(alias("agent"))))
  private val client = HttpClient.newHttpClient()

  private def withServer(limits: ClientLimits)(test: Int => Unit): Unit =
    val server = HttpServer("127.0.0.1", 0, AuthFilter(auth, limits), Seq("/whoami" -> WhoAmI()))
    server.start()
    try test(server.port)
    finally server.stop()

  private def get(port: Int, authorization: Option[String]): HttpResponse[String] =
    val builder = HttpRequest.newBuilder(URI.create(s"http://127.0.0.1:$port/whoami"))
    authorization.foreach(builder.header("Authorization", _))
    client.send(builder.GET().build(), HttpResponse.BodyHandlers.ofString())

  "the server" should "pass an authenticated request to its servlet, with the user" in {
    val limits = FakeLimits()
    withServer(limits) { port =>
      val r = get(port, Some("Bearer secret-a"))
      assert(r.statusCode == 200)
      assert(r.body == "agent")
      assert(limits.events.toSeq == Seq("admit 127.0.0.1", "succeeded 127.0.0.1"))
    }
  }

  it should "answer a bare 401 to a missing or wrong token, and count the failure" in {
    val limits = FakeLimits()
    withServer(limits) { port =>
      for header <- Seq(None, Some("Bearer wrong")) do
        val r = get(port, header)
        assert(r.statusCode == 401)
        assert(r.body.isEmpty)
        assert(r.headers.firstValue("WWW-Authenticate").toScala.contains("Bearer"))
      assert(limits.events.count(_ == "failed 127.0.0.1") == 2)
      assert(limits.events.exists(_.startsWith("ignored ")))
    }
  }

  it should "answer a bare 429 to an address over its limit, before looking at the token" in {
    val limits = FakeLimits(Admission.RateLimited)
    withServer(limits) { port =>
      val r = get(port, Some("Bearer secret-a"))
      assert(r.statusCode == 429)
      assert(r.body.isEmpty)
      assert(!limits.events.exists(_.startsWith("succeeded")))
    }
  }

  it should "answer a bare 403 to a locked-out address, even with a good token" in {
    val limits = FakeLimits(Admission.LockedOut)
    withServer(limits) { port =>
      val r = get(port, Some("Bearer secret-a"))
      assert(r.statusCode == 403)
      assert(r.body.isEmpty)
    }
  }

  it should "not tell its name or version" in {
    withServer(FakeLimits()) { port =>
      val r = get(port, None)
      assert(r.headers.firstValue("Server").isEmpty)
    }
  }

  it should "report the port it bound" in {
    withServer(FakeLimits())(port => assert(port > 0))
  }

  /** A directory with a keystore, shared by the TLS tests: `keytool` takes about a second. */
  private lazy val keystore: Path = Keystores.selfSigned(Files.createTempDirectory("keryx-tls").resolve("keryx.p12"))

  "a server with TLS" should "answer over HTTPS with its certificate, and not over plain HTTP" in {
    val tls    = Tls.load(keystore, Keystores.Password).fold(e => fail(e), identity)
    val server = HttpServer("127.0.0.1", 0, AuthFilter(auth, FakeLimits()), Seq("/whoami" -> WhoAmI()), Some(tls))
    server.start()
    try
      val trusting = HttpClient.newBuilder().sslContext(Keystores.trusting(keystore)).build()
      val request  = HttpRequest.newBuilder(URI.create(s"https://127.0.0.1:${server.port}/whoami"))
        .header("Authorization", "Bearer secret-a").GET().build()
      val r = trusting.send(request, HttpResponse.BodyHandlers.ofString())
      assert((r.statusCode, r.body) == (200, "agent"))
      assert(r.headers.firstValue("Server").isEmpty)
      intercept[IOException](get(server.port, Some("Bearer secret-a")))
    finally server.stop()
  }

  "a keystore" should "be refused when missing, under a wrong password, or without a private key" in {
    val certificate = keystore.resolveSibling("certificate.p12")
    Using.resource(Files.newOutputStream(certificate))(
      Keystores.certificateOnly(keystore).store(_, Keystores.Password.toCharArray))
    assert(Tls.load(keystore.resolveSibling("none.p12"), "x").left.exists(_.contains("none.p12")))
    val wrong = Tls.load(keystore, "wrong-password")
    assert(wrong.left.exists(e => e.contains("password") && !e.contains("wrong-password")), wrong)
    assert(Tls.load(certificate, Keystores.Password).left.exists(_.contains("private key")))
  }

  "a loopback host" should "be told from one other machines can reach" in {
    for local <- Seq("127.0.0.1", "127.1.2.3", "localhost", "::1") do assert(HttpServer.isLoopback(local), local)
    for open <- Seq("0.0.0.0", "::", "192.168.1.10") do assert(!HttpServer.isLoopback(open), open)
  }
