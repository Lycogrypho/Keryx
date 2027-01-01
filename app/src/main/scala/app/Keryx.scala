package it.grypho.scala.keryx
package app

import core.*
import engine.*
import http.{AuthFilter, HttpServer, Tls, TokenAuth, WebApi, WebhookAdapter, WebhookSecret}
import mcp.McpEndpoint
import store.SqliteMessageStore
import sttp.client4.DefaultSyncBackend
import telegram.{TelegramAdapter, TelegramApi, TelegramInbound, TelegramPoller}
import xmpp.{SmackLink, XmppAccount, XmppAdapter, XmppInbound, XmppLink}

import scala.util.control.NonFatal

/** The running relay: every module wired together (DN3, DN15). [[Keryx.start]] starts it and
 *  [[stop]] stops it in reverse order. */
final class Keryx private (store: SqliteMessageStore, engine: Engine, engineThread: Thread, server: HttpServer,
                           endpoint: McpEndpoint, poller: Option[(TelegramPoller, Thread)], xmpp: Option[XmppLink]):

  private var stopped = false

  /** The HTTP port bound. */
  def httpPort: Int = server.port

  /** Stops the Telegram poller, the HTTP server, the engine, the XMPP connection, the MCP server and
   *  the store, in that order, so nothing is accepted that cannot be stored. Deliveries under way, and
   *  messages that came in over XMPP meanwhile, are resumed at the next start. Calling it again does nothing. */
  def stop(): Unit = synchronized {
    if !stopped then
      stopped = true
      poller.foreach(Keryx.stopPolling)
      server.stop()
      engine.stop()
      engineThread.join(10_000)
      xmpp.foreach(_.stop())
      endpoint.close()
      store.close()
  }

/** Starts [[Keryx]]. */
object Keryx:

  private val log = System.getLogger("keryx")

  /** How long Telegram may hold a poll open, in seconds. */
  private val PollSeconds = 30

  /** How many times longer JSON escaping can make a text. */
  private val JsonGrowth = 6

  /** The room for the JSON-RPC envelope around a text, in bytes. */
  private val JsonEnvelope = 8 * 1024

  /** The largest message body whose request still has a size that fits an `Int` (F_0059). */
  private[app] val LargestBody: Int = (Int.MaxValue - JsonEnvelope) / JsonGrowth

  /** The largest request that can carry a message.
   *  @param body the largest message body, in bytes, at most [[LargestBody]]
   *  @return the request's size in bytes */
  private[app] def requestBytes(body: Int): Int = body * JsonGrowth + JsonEnvelope

  /** Stops a Telegram poller and waits for its thread, without waiting for the poll under way. */
  private def stopPolling(poller: TelegramPoller, thread: Thread): Unit =
    poller.stop()
    thread.interrupt()
    thread.join(5_000)

  /** Opens the keystore the configuration names, if any.
   *  @param config  the checked configuration
   *  @param secrets the secrets
   *  @return the key and certificate for HTTPS, `None` for plain HTTP, or why they cannot be used */
  def openTls(config: KeryxConfig, secrets: SecretStore): Either[String, Option[Tls]] =
    config.http.tls match
      case None => Right(None)
      case Some(t) =>
        secrets.secret(t.passwordSecret).toRight(s"the secrets file has no '${t.passwordSecret}'")
          .flatMap(Tls.load(t.keystore, _)).map(Some(_))

  /** Starts the relay. On a failure, what was started is stopped again before the failure goes up.
   *  @param config  the checked configuration
   *  @param secrets the secrets, holding every required one
   *  @param clock   the clock
   *  @param ids     the source of message IDs
   *  @param telegramAddress the Bot API's address
   *  @param openXmpp        makes the XMPP connection for Keryx's account
   *  @return the running relay */
  def start(config: KeryxConfig, secrets: SecretStore, clock: Clock = SystemClock,
            ids: IdGenerator = RandomIds(), telegramAddress: String = TelegramApi.Address,
            openXmpp: XmppAccount => XmppLink = SmackLink(_)): Keryx =
    def secret(name: String): String =
      secrets.secret(name).getOrElse(throw IllegalArgumentException(s"the secrets file has no '$name'"))
    val undo = scala.collection.mutable.Stack.empty[() => Unit]
    try
      val tls   = openTls(config, secrets).fold(e => throw IllegalArgumentException(e), identity)
      val store = SqliteMessageStore.open(config.storePath)
      undo.push(() => store.close())

      val telegram = config.telegram.map(t => (t, TelegramApi(secret(t.botTokenSecret), DefaultSyncBackend(), telegramAddress)))
      val link     = config.xmpp.map(x => openXmpp(XmppAccount(x.address, secret(x.passwordSecret), x.host, x.port)))
      val hookSecrets = config.webhooks.map((url, name) =>
        url -> WebhookSecret.parse(secret(name)).fold(e => throw IllegalArgumentException(s"the secret '$name' $e"), identity))
      val adapters: Map[ChannelKind, ChannelAdapter | ItemAdapter] =
        (telegram.map((_, api) => ChannelKind.Telegram -> TelegramAdapter(api)) ++
          link.map(l => ChannelKind.Xmpp -> XmppAdapter(l)) ++
          Option.when(hookSecrets.nonEmpty)(ChannelKind.Webhook -> WebhookAdapter(hookSecrets.get, clock))).toMap

      val es        = config.engine
      val breakers  = Breakers(es.breakerThreshold, es.breakerOpenFor)
      val notices   = config.admin.flatMap(config.directory.user).map(OutageNotices(_, store, ids, breakers, es.noticeInterval))
      val deliverer = Deliverer(store, config.directory, adapters, clock, ids, es, breakers, d => Thread.sleep(d.toMillis),
                                notices)
      val engine    = Engine(deliverer, store, clock, es, config.retention)
      val engineThread = Thread.ofVirtual().name("keryx-engine").start(() => engine.run())
      undo.push { () => engine.stop(); engineThread.join(10_000) }

      val relay = GuardedRelay(EngineRelay(Router(config.directory, config.access), store, engine.submit, ids, clock),
                               config.limits, clock)

      def has(kind: ChannelKind)(user: UserAlias): Boolean =
        config.directory.user(user).exists(_.channels.exists(_.kind == kind))
      val largest  = requestBytes(config.limits.maxBodyBytes)
      val endpoint = McpEndpoint(relay, AuthFilter.caller, has(ChannelKind.Mcp), largest)
      undo.push(() => endpoint.close())
      val api    = WebApi(relay, has(ChannelKind.Api), largest)
      val docs   = Option.when(config.http.docs)(WebApi.DocsPath -> api.docs(McpEndpoint.version))
      val server = HttpServer(config.http.host, config.http.port,
                              AuthFilter(TokenAuth(config.tokens), HttpLimits(config.limits, clock), docs.map(_._1).toSet),
                              Seq(McpEndpoint.Path -> endpoint.servlet, WebApi.Path -> api.servlet) ++ docs, tls)
      server.start()
      undo.push(() => server.stop())

      val ignored = IgnoredLog(config.limits.ignoredLogPerMinute, clock)
      val poller = telegram.map { (settings, api) =>
        def reply(chat: String, text: String): Unit =
          api.sendMessage(chat, Render.fit(text, ChannelKind.Telegram.textLimit)) match
            case DeliveryOutcome.Sent(_) => ()
            case other                   => log.log(System.Logger.Level.WARNING, s"telegram reply not sent: $other")
        val inbound = TelegramInbound(config.directory.identify, relay, reply, ignored.ignored, settings.allowBots, clock)
        val p       = TelegramPoller(offset => api.getUpdates(offset, PollSeconds), inbound.handle)
        (p, Thread.ofVirtual().name("keryx-telegram").start(() => p.run()))
      }
      poller.foreach((p, t) => undo.push(() => stopPolling(p, t)))
      link.foreach { l =>
        def reply(to: String, text: String): Unit = l.send(to, Render.fit(text, ChannelKind.Xmpp.textLimit)) match
          case DeliveryOutcome.Sent(_) => ()
          case other                   => log.log(System.Logger.Level.WARNING, s"xmpp reply not sent: $other")
        undo.push(() => l.stop())
        l.start(XmppInbound(config.directory.identify, relay, reply, ignored.ignored, clock).handle)
      }
      val scheme = if tls.isDefined then "https" else "http"
      log.log(System.Logger.Level.INFO, s"keryx started: $scheme on ${config.http.host}:${server.port}" +
        telegram.fold("")(_ => ", telegram polling") + link.fold("")(_ => ", xmpp connecting"))
      Keryx(store, engine, engineThread, server, endpoint, poller, link)
    catch
      case NonFatal(e) =>
        while undo.nonEmpty do
          try undo.pop()()
          catch case NonFatal(u) => e.addSuppressed(u)
        throw e
