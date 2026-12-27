package it.grypho.scala.keryx
package http

import core.*
import jakarta.servlet.http.{HttpServlet, HttpServletRequest, HttpServletResponse}
import org.scalatest.flatspec.AnyFlatSpec

import java.net.URI
import java.net.http.{HttpClient, HttpRequest, HttpResponse}
import scala.collection.mutable
import scala.jdk.OptionConverters.*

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
      resp.getWriter.print(AuthFilter.user(req).fold("nobody")(_.value))

  private val auth   = TokenAuth(Map(TokenAuth.sha256Hex("secret-a") -> alias("agent")))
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
