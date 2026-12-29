package it.grypho.scala.keryx
package app

import io.modelcontextprotocol.json.McpJsonDefaults
import mcp.McpEndpoint

import java.net.URI
import java.net.http.{HttpClient, HttpRequest, HttpResponse}
import javax.net.ssl.SSLContext
import scala.jdk.CollectionConverters.*

/** A minimal MCP client for tests: JSON-RPC over HTTP POST to Keryx's endpoint.
 *  @param port  the server's port
 *  @param token the bearer token, if any
 *  @param tls   the TLS context for HTTPS; without it, plain HTTP */
final class McpTestClient(port: Int, token: Option[String], tls: Option[SSLContext] = None):

  private val client = tls.fold(HttpClient.newHttpClient())(HttpClient.newBuilder().sslContext(_).build())
  private val scheme = if tls.isDefined then "https" else "http"
  private val mapper = McpJsonDefaults.getMapper

  private def deep(v: Any): Any = v match
    case m: Map[?, ?] => m.map((k, x) => k -> deep(x)).asJava
    case s: Seq[?]    => s.map(deep).asJava
    case other        => other

  /** One JSON-RPC call.
   *  @return the HTTP status and, on a 200 with a result, the result */
  def rpc(method: String, params: Map[String, Any]): (Int, Option[Map[String, Any]]) =
    val body = mapper.writeValueAsString(deep(Map("jsonrpc" -> "2.0", "id" -> 1, "method" -> method, "params" -> params)))
    val b = HttpRequest.newBuilder(URI.create(s"$scheme://127.0.0.1:$port${McpEndpoint.Path}"))
      .header("Content-Type", "application/json")
      .header("Accept", "application/json, text/event-stream")
      .POST(HttpRequest.BodyPublishers.ofString(body))
    token.foreach(t => b.header("Authorization", s"Bearer $t"))
    val r = client.send(b.build(), HttpResponse.BodyHandlers.ofString())
    val result = Option.when(r.statusCode == 200 && r.body.nonEmpty) {
      mapper.readValue(r.body, classOf[java.util.Map[String, Any]]).asScala.get("result")
        .collect { case m: java.util.Map[?, ?] => m.asScala.toMap.map((k, v) => k.toString -> (v: Any)) }
    }.flatten
    (r.statusCode, result)

  /** One tool call.
   *  @return the text of the answer and whether it is an error */
  def call(tool: String, args: Map[String, Any]): (String, Boolean) =
    val (status, result) = rpc("tools/call", Map("name" -> tool, "arguments" -> args))
    val r = result.getOrElse(throw AssertionError(s"tools/call $tool: HTTP $status, no result"))
    val content = r("content").asInstanceOf[java.util.List[java.util.Map[String, Any]]].asScala
    (content.map(_.get("text").toString).mkString, r.get("isError").contains(true))
