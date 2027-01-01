package it.grypho.scala.keryx
package app

import core.*
import engine.EngineRelay
import http.{AuthFilter, HttpServer, TokenAuth}
import io.modelcontextprotocol.json.McpJsonDefaults
import mcp.McpEndpoint
import org.scalatest.flatspec.AnyFlatSpec
import testkit.*

import java.net.URI
import java.net.http.{HttpClient, HttpRequest, HttpResponse}
import scala.jdk.CollectionConverters.*

/** F_0011: an MCP client's calls through Jetty, the token filter and the SDK, to the relay (DN10). */
class McpEndToEndTest extends AnyFlatSpec:

  private def alias(s: String): UserAlias = UserAlias.parse(s).fold(e => fail(e), identity)

  private val owner     = User(alias("owner"), List(ChannelIdentity(ChannelKind.Telegram, "1001")))
  private val agent     = User(alias("agent"), List(ChannelIdentity(ChannelKind.Mcp, "agent")))
  private val directory = StaticDirectory(Seq(owner, agent))
  private val access    = AccessPolicy.build(directory.users.map(_.alias), Map.empty, List(AccessEntry.Everyone))
    .fold(es => fail(es.mkString), identity)

  private val client = HttpClient.newHttpClient()
  private val mapper = McpJsonDefaults.getMapper

  private final class Running:
    val store    = MemoryStore()
    val relay    = EngineRelay(Router(directory, access), store, _ => true, CountingIds(), ManualClock())
    val auth     = TokenAuth(Map(TokenAuth.sha256Hex("agent-token") -> Caller(agent.alias),
                                 TokenAuth.sha256Hex("owner-token") -> Caller(owner.alias)))
    val endpoint = McpEndpoint(relay, AuthFilter.caller, _ == agent.alias, 64 * 1024)
    val server   = HttpServer("127.0.0.1", 0, AuthFilter(auth, HttpLimits(engine.LimitSettings(), ManualClock(), _ => ())),
                              Seq(McpEndpoint.Path -> endpoint.servlet))
    server.start()

    def stop(): Unit =
      server.stop()
      endpoint.close()

    /** One JSON-RPC call: the status and, on success, the result. */
    def rpc(method: String, params: Map[String, Any], token: Option[String] = Some("agent-token"))
        : (Int, Option[Map[String, Any]]) =
      val body = mapper.writeValueAsString(Map("jsonrpc" -> "2.0", "id" -> 1, "method" -> method,
                                               "params" -> deep(params)).asJava)
      val b = HttpRequest.newBuilder(URI.create(s"http://127.0.0.1:${server.port}${McpEndpoint.Path}"))
        .header("Content-Type", "application/json")
        .header("Accept", "application/json, text/event-stream")
        .POST(HttpRequest.BodyPublishers.ofString(body))
      token.foreach(t => b.header("Authorization", s"Bearer $t"))
      val r = client.send(b.build(), HttpResponse.BodyHandlers.ofString())
      val result = Option.when(r.statusCode == 200 && r.body.nonEmpty) {
        val reply = mapper.readValue(r.body, classOf[java.util.Map[String, Any]]).asScala
        Option(reply.getOrElse("result", null)).fold(fail(s"no result: ${r.body}"))(
          _.asInstanceOf[java.util.Map[String, Any]].asScala.toMap)
      }
      (r.statusCode, result)

    def call(tool: String, args: Map[String, Any], token: String = "agent-token"): (String, Boolean) =
      val (status, result) = rpc("tools/call", Map("name" -> tool, "arguments" -> args), Some(token))
      assert(status == 200)
      val r       = result.getOrElse(fail("no result"))
      val content = r("content").asInstanceOf[java.util.List[java.util.Map[String, Any]]].asScala
      (content.map(_.get("text").toString).mkString, r.get("isError").contains(true))

  private def deep(v: Any): Any = v match
    case m: Map[?, ?] => m.map((k, x) => k -> deep(x)).asJava
    case s: Seq[?]    => s.map(deep).asJava
    case other        => other

  private def withServer(test: Running => Unit): Unit =
    val r = Running()
    try test(r)
    finally r.stop()

  "the MCP endpoint" should "refuse a client without a token" in withServer { r =>
    assert(r.rpc("tools/list", Map.empty, token = None)._1 == 401)
  }

  it should "initialize and list the four tools" in withServer { r =>
    val (status, init) = r.rpc("initialize", Map("protocolVersion" -> "2025-06-18", "capabilities" -> Map.empty,
                                                 "clientInfo" -> Map("name" -> "test", "version" -> "1")))
    assert(status == 200)
    assert(init.flatMap(_.get("serverInfo")).map(_.asInstanceOf[java.util.Map[String, Any]].get("name")).contains("keryx"))
    val tools = r.rpc("tools/list", Map.empty)._2.getOrElse(fail("no result"))("tools")
      .asInstanceOf[java.util.List[java.util.Map[String, Any]]].asScala.map(_.get("name"))
    assert(tools.toSet == Set("send", "recipients", "mailbox", "ack"))
  }

  it should "send as the token's user, and refuse an unknown recipient" in withServer { r =>
    assert(r.call("send", Map("to" -> "owner", "text" -> "hello")) == ("accepted #0001", false))
    assert(r.store.all.map(d => (d.envelope.sender, d.recipient, d.envelope.body.asText)) ==
             Seq((agent.alias, owner.alias, "hello")))
    assert(r.call("send", Map("to" -> "ghost", "text" -> "x")) == (RouteError.UnknownRecipientText, true))
  }

  it should "serve only a user with an mcp channel (F_0071)" in withServer { r =>
    for (tool, args) <- Seq("send" -> Map("to" -> "agent", "text" -> "x"), "recipients" -> Map.empty[String, Any]) do
      assert(r.call(tool, args, token = "owner-token") == ("owner has no mcp channel", true))
    assert(r.store.all.isEmpty)
  }

  it should "read and acknowledge the caller's mailbox" in withServer { r =>
    r.relay.send(owner.alias, ChannelKind.Telegram, "agent", None, "for you")
    r.store.all.foreach(d => r.store.update(d.id, DeliveryState.Stored(ChannelKind.Mcp)))
    val (text, isError) = r.call("mailbox", Map.empty)
    assert(!isError)
    assert(text.contains("\"for you\""))
    assert(r.call("ack", Map("ids" -> Seq(CountingIds.id(1).value))) == ("acknowledged 1", false))
    assert(r.relay.mailbox(agent.alias, ChannelKind.Mcp, 10).isEmpty)
  }
