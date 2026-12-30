package it.grypho.scala.keryx
package app

import com.sun.net.httpserver.{HttpExchange, HttpServer as JdkHttpServer}

import java.net.{InetAddress, InetSocketAddress, ServerSocket}
import java.nio.charset.StandardCharsets.UTF_8
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.{ConcurrentLinkedQueue, Executors}
import scala.jdk.CollectionConverters.*

/** A Telegram Bot API on this machine that is unreachable until [[start]]: its port refuses
 *  connections. It has no updates, and it takes every message. */
final class FakeBotApi:

  private val loopback = InetAddress.getLoopbackAddress
  private val port     = scala.util.Using.resource(ServerSocket(0, 1, loopback))(_.getLocalPort)
  private val received = ConcurrentLinkedQueue[(String, String)]()

  @volatile private var server = Option.empty[JdkHttpServer]

  /** Its address, valid also before [[start]]. */
  val address: String = s"http://127.0.0.1:$port"

  private val asked = AtomicInteger(0)

  /** How many times it was asked for updates. */
  def polls: Int = asked.get

  /** The messages taken, oldest first: the request's path and the body. */
  def sent: Seq[(String, String)] = received.asScala.toSeq

  /** Begins to accept connections. */
  def start(): Unit =
    val s = JdkHttpServer.create(InetSocketAddress(loopback, port), 0)
    s.setExecutor(Executors.newVirtualThreadPerTaskExecutor())
    s.createContext("/", exchange => answer(exchange))
    s.start()
    server = Some(s)

  /** Stops, if it was started. */
  def stop(): Unit = server.foreach(_.stop(0))

  private def answer(exchange: HttpExchange): Unit =
    val path = exchange.getRequestURI.getPath
    val body = String(exchange.getRequestBody.readAllBytes(), UTF_8)
    val json =
      if path.endsWith("/sendMessage") then
        received.add((path, body))
        s"""{"ok":true,"result":{"message_id":${received.size}}}"""
      else
        asked.incrementAndGet()
        Thread.sleep(200) // a long poll with nothing to say
        """{"ok":true,"result":[]}"""
    val bytes = json.getBytes(UTF_8)
    exchange.sendResponseHeaders(200, bytes.length)
    exchange.getResponseBody.write(bytes)
    exchange.close()
