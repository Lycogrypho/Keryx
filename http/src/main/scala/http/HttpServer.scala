package it.grypho.scala.keryx
package http

import jakarta.servlet.{DispatcherType, Filter}
import jakarta.servlet.http.HttpServlet
import org.eclipse.jetty.ee11.servlet.{FilterHolder, ServletContextHandler, ServletHolder}
import org.eclipse.jetty.server.{HttpConfiguration, HttpConnectionFactory, SecureRequestCustomizer, Server, ServerConnector,
  SslConnectionFactory}

import java.net.InetAddress
import java.util.EnumSet
import scala.util.Try

/** Embedded Jetty (DN11): one connector, a filter on every path, and the servlets it is given. With a
 *  key it speaks HTTPS only. Without one it speaks plain HTTP: on a non-loopback address the tokens
 *  then cross the network in clear, which the configuration must allow and which is warned about at
 *  start (F_0041).
 *  @param host       the interface to bind
 *  @param listenPort the TCP port; 0 picks a free one
 *  @param filter     the filter in front of every servlet
 *  @param servlets   each servlet with its path specification, e.g. `/mcp`
 *  @param tls        the key and certificate for HTTPS, if any */
final class HttpServer(host: String, listenPort: Int, filter: Filter, servlets: Seq[(String, HttpServlet)],
                       tls: Option[Tls] = None):

  private val log    = System.getLogger("keryx.http")
  private val server = Server()

  private val connector =
    val config = HttpConfiguration()
    config.setSendServerVersion(false)
    config.setSendXPoweredBy(false)
    val http = HttpConnectionFactory(config)
    val c = tls match
      case None => ServerConnector(server, http)
      case Some(t) =>
        // No check of the client's Host header against the certificate: clients verify the certificate, and
        // the check would refuse one that reaches Keryx by IP address or through a proxy.
        config.addCustomizer(SecureRequestCustomizer(false))
        ServerConnector(server, SslConnectionFactory(t.contextFactory, http.getProtocol), http)
    c.setHost(host)
    c.setPort(listenPort)
    c

  server.addConnector(connector)
  server.setHandler {
    val context = ServletContextHandler()
    context.setContextPath("/")
    context.addFilter(FilterHolder(filter), "/*", EnumSet.of(DispatcherType.REQUEST))
    servlets.foreach((path, servlet) => context.addServlet(ServletHolder(servlet), path))
    context
  }

  /** Starts listening. */
  def start(): Unit =
    if tls.isEmpty && !HttpServer.isLoopback(host) then
      log.log(System.Logger.Level.WARNING, s"plain HTTP on $host: bearer tokens cross the network in clear")
    server.start()

  /** Stops listening and waits for the requests under way. */
  def stop(): Unit = server.stop()

  /** The port bound, once started. */
  def port: Int = connector.getLocalPort

/** What the configuration's checks need to know about [[HttpServer]]. */
object HttpServer:

  /** Whether only this machine can reach a server bound to a host.
   *  @param host a name or an address
   *  @return `true` for a loopback address; `false` for any other, and for a name that does not resolve */
  def isLoopback(host: String): Boolean = Try(InetAddress.getByName(host)).toOption.exists(_.isLoopbackAddress)
