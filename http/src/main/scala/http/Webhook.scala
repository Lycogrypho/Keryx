package it.grypho.scala.keryx
package http

import core.*
import core.DeliveryOutcome.*

import java.io.IOException
import java.net.http.{HttpClient, HttpConnectTimeoutException, HttpRequest, HttpResponse, HttpTimeoutException}
import java.net.{ConnectException, URI}
import java.nio.charset.StandardCharsets.UTF_8
import java.util.Base64
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import javax.net.ssl.SSLException
import scala.concurrent.duration.*
import scala.util.Try

/** Calls a program at its URL when a message arrives for it (DN11, F_0019): a POST of the JSON the web API
 *  gives for a mailbox item, signed as [[WebhookSecret.sign]] says. No redirect is followed, so nothing but the
 *  configuration decides where a message goes. Failures never show the URL, which may hold a key of its own.
 *  @param secretOf the secret for a URL in the configuration
 *  @param clock    the clock, for the signature's time
 *  @param timeout  how long the program may take to answer */
final class WebhookAdapter(secretOf: String => Option[WebhookSecret], clock: Clock,
                           timeout: FiniteDuration = 20.seconds) extends ItemAdapter:

  private val client = HttpClient.newBuilder.version(HttpClient.Version.HTTP_1_1)
    .followRedirects(HttpClient.Redirect.NEVER).connectTimeout(java.time.Duration.ofSeconds(10)).build()

  def kind: ChannelKind = ChannelKind.Webhook

  def send(to: ChannelIdentity, item: MailboxItem): DeliveryOutcome =
    secretOf(to.address).fold(Permanent("the webhook has no secret"))(post(to.address, item, _))

  private def post(url: String, item: MailboxItem, secret: WebhookSecret): DeliveryOutcome =
    val body    = upickle.default.write(Item.of(item))
    val seconds = clock.now().epochMilli / 1000
    val request = HttpRequest.newBuilder(URI.create(url)).timeout(java.time.Duration.ofMillis(timeout.toMillis))
      .header("Content-Type", "application/json").header("User-Agent", "Keryx")
      .header("webhook-id", item.id.value).header("webhook-timestamp", seconds.toString)
      .header("webhook-signature", secret.sign(item.id.value, seconds, body))
      .POST(HttpRequest.BodyPublishers.ofString(body, UTF_8)).build()
    try
      // Only the status counts: the answer's body is not read, however long it is.
      val answer = client.send(request, HttpResponse.BodyHandlers.ofInputStream())
      answer.body.close()
      WebhookAdapter.outcome(answer.statusCode, Option(answer.headers.firstValue("Retry-After").orElse(null)))
    catch
      case _: (HttpConnectTimeoutException | ConnectException) => Transient("cannot connect to the webhook", None)
      case _: HttpTimeoutException                             => Ambiguous("no answer from the webhook in time")
      case _: SSLException => Transient("no secure connection to the webhook: check its certificate", None)
      case _: IOException  => Ambiguous("the connection to the webhook broke")

/** Reads what a webhook answers, and its URL in the configuration. */
object WebhookAdapter:

  /** What a status code means for the delivery.
   *  @param status     the code
   *  @param retryAfter the header of that name, if any; only a number of seconds is understood
   *  @return sent for 2xx, transient for what may pass, permanent for the rest */
  private[http] def outcome(status: Int, retryAfter: Option[String]): DeliveryOutcome =
    status match
      case s if s >= 200 && s < 300 => Sent()
      case s if s >= 300 && s < 400 => Permanent(s"HTTP $s: redirects are not followed")
      case s if s >= 500 || s == 408 || s == 425 || s == 429 =>
        Transient(s"HTTP $s", retryAfter.flatMap(_.trim.toIntOption).filter(_ >= 0).map(_.seconds))
      case s => Permanent(s"HTTP $s")

  /** Checks a webhook's URL. Plain HTTP is allowed only to this machine, named `localhost` or by a loopback
   *  address: another name could come to lead elsewhere.
   *  @param text the URL
   *  @return the URL, or why it cannot be used, without quoting it */
  def parseUrl(text: String): Either[String, String] =
    Try(URI.create(text)).toOption.filter(u => u.isAbsolute && u.getHost != null) match
      case None => Left("not a complete URL")
      case Some(u) =>
        val address = u.getHost.matches("[0-9.]+|\\[.+\\]")
        val local   = u.getHost.equalsIgnoreCase("localhost") || (address && HttpServer.isLoopback(u.getHost))
        for
          _ <- Either.cond(u.getRawUserInfo == null, (), "a user or password in the URL is not supported")
          _ <- Either.cond(u.getRawFragment == null, (), "the URL has a fragment ('#')")
          _ <- Either.cond(u.getPort == -1 || (u.getPort >= 1 && u.getPort <= 65535), (), "the port must be between 1 and 65535")
          _ <- u.getScheme.toLowerCase match
                 case "https"         => Right(())
                 case "http" if local => Right(())
                 case "http"          => Left("http is allowed only to this machine: use https")
                 case _               => Left("the URL must start with https")
        yield text

/** The key a webhook's calls are signed with, by the open scheme of standardwebhooks.com, for which libraries exist
 *  in many languages.
 *  @param key the key's bytes */
final class WebhookSecret private (key: Array[Byte]):

  /** Signs a call.
   *  @param id      the message's ID, sent as `webhook-id`
   *  @param seconds the time of the call since the epoch, sent as `webhook-timestamp`
   *  @param body    the call's body
   *  @return the signature, to send as `webhook-signature`: the HMAC-SHA256 of the three, joined by dots */
  def sign(id: String, seconds: Long, body: String): String =
    val mac = Mac.getInstance("HmacSHA256")
    mac.init(SecretKeySpec(key, "HmacSHA256"))
    "v1," + Base64.getEncoder.encodeToString(mac.doFinal(s"$id.$seconds.$body".getBytes(UTF_8)))

  override def toString: String = "WebhookSecret(...)"

/** Reads [[WebhookSecret]] values. */
object WebhookSecret:

  private val Prefix = "whsec_"

  /** A secret as the scheme writes it: Base64 of 24 to 64 random bytes, with or without `whsec_` before it.
   *  @param text the secret
   *  @return the secret, or why it is not one, without quoting it */
  def parse(text: String): Either[String, WebhookSecret] =
    Try(Base64.getDecoder.decode(text.stripPrefix(Prefix))).toOption.filter(k => k.length >= 24 && k.length <= 64)
      .map(WebhookSecret(_)).toRight("must be 24 to 64 random bytes in Base64, as 'openssl rand -base64 32' gives")
