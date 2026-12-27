package it.grypho.scala.keryx
package http

import jakarta.servlet.{DispatcherType, Filter}
import jakarta.servlet.http.HttpServlet
import org.eclipse.jetty.ee11.servlet.{FilterHolder, ServletContextHandler, ServletHolder}
import org.eclipse.jetty.server.{HttpConfiguration, HttpConnectionFactory, Server, ServerConnector}

import java.net.InetAddress
import java.util.EnumSet

/** Embedded Jetty (DN11): one connector, a filter on every path, and the servlets it is given. Plain
 *  HTTP: on a non-loopback address the tokens cross the network in clear, which is warned about at
 *  start (F_0010).
 *  @param host       the interface to bind
 *  @param listenPort the TCP port; 0 picks a free one
 *  @param filter     the filter in front of every servlet
 *  @param servlets   each servlet with its path specification, e.g. `/mcp` */
final class HttpServer(host: String, listenPort: Int, filter: Filter, servlets: Seq[(String, HttpServlet)]):

  private val log    = System.getLogger("keryx.http")
  private val server = Server()

  private val connector =
    val config = HttpConfiguration()
    config.setSendServerVersion(false)
    config.setSendXPoweredBy(false)
    val c = ServerConnector(server, HttpConnectionFactory(config))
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
    if !InetAddress.getByName(host).isLoopbackAddress then
      log.log(System.Logger.Level.WARNING,
              s"plain HTTP on $host: bearer tokens cross the network in clear; use TLS through a reverse proxy")
    server.start()

  /** Stops listening and waits for the requests under way. */
  def stop(): Unit = server.stop()

  /** The port bound, once started. */
  def port: Int = connector.getLocalPort
