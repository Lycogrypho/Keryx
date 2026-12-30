package it.grypho.scala.keryx
package telegram

import core.*
import core.DeliveryOutcome.*
import sttp.client4.*

import scala.concurrent.duration.*
import scala.util.Try
import scala.util.control.NonFatal

/** A message received by the bot.
 *  @param fromId      the sender's Telegram user ID
 *  @param isBot       whether the sender is a bot
 *  @param chatId      the chat it was written in
 *  @param privateChat whether that chat is a private chat with the bot
 *  @param text        its text, if it has one (a sticker or a photo has none)
 *  @param replyTo     Telegram's ID of the message it replies to, if it is a native reply */
final case class IncomingMessage(fromId: Long, isBot: Boolean, chatId: Long, privateChat: Boolean,
                                 text: Option[String], replyTo: Option[String] = None)

/** One update from `getUpdates`.
 *  @param id      its ID, for the next poll's offset
 *  @param message the new message it carries, if it is one */
final case class Update(id: Long, message: Option[IncomingMessage])

/** The two Bot API calls Keryx needs (DN14), over sttp's synchronous backend. The token is part of
 *  every URL, so no exception's text is ever passed on: failures are reported by kind.
 *  @param token   the bot's token
 *  @param backend the HTTP backend
 *  @param base    the API's address */
final class TelegramApi(token: String, backend: SyncBackend, base: String = TelegramApi.Address):

  private def endpoint(method: String) = uri"$base/bot$token/$method"

  /** Long-polls for new updates.
   *  @param offset         the first update ID wanted; earlier ones are confirmed
   *  @param timeoutSeconds how long Telegram may hold the request open
   *  @return the updates, or why the poll failed */
  def getUpdates(offset: Long, timeoutSeconds: Int): Either[String, Seq[Update]] =
    val request = basicRequest
      .get(endpoint("getUpdates").addParams("offset" -> offset.toString, "timeout" -> timeoutSeconds.toString,
                                            "allowed_updates" -> """["message"]"""))
      .readTimeout((timeoutSeconds + 10).seconds)
      .response(asStringAlways)
    attempt(request) match
      case Left(failure) => Left(failure.toString)
      case Right((200, json)) =>
        json.flatMap(j => Try(j("result").arr.map(TelegramApi.update).toSeq).toOption)
          .toRight("unreadable answer from Telegram")
      case Right((code, json)) => Left(TelegramApi.describe(code, json))

  /** Sends a text to a chat.
   *  @param chat the chat's ID
   *  @param text the text, within Telegram's limit
   *  @return what the attempt produced */
  def sendMessage(chat: String, text: String): DeliveryOutcome =
    val chatId  = chat.toLongOption.fold(ujson.Str(chat): ujson.Value)(id => ujson.Num(id.toDouble))
    val request = basicRequest
      .post(endpoint("sendMessage"))
      .contentType("application/json")
      .body(ujson.write(ujson.Obj("chat_id" -> chatId, "text" -> text)))
      .readTimeout(30.seconds)
      .response(asStringAlways)
    attempt(request) match
      case Left(failure)                => failure
      case Right((200, json))           => Sent(json.flatMap(j => Try(TelegramApi.messageId(j("result"))).toOption))
      case Right((429, json))           => Transient(TelegramApi.describe(429, json), TelegramApi.retryAfter(json))
      case Right((code, json)) if code >= 500 => Transient(TelegramApi.describe(code, json), None)
      case Right((code, json))          => Permanent(TelegramApi.describe(code, json))

  /** Sends a request: the status and the body as JSON if it is JSON, or the failure, by kind. */
  private def attempt(request: Request[String]): Either[DeliveryOutcome, (Int, Option[ujson.Value])] =
    try
      val response = request.send(backend)
      Right((response.code.code, Try(ujson.read(response.body)).toOption))
    catch
      case _: SttpClientException.ConnectException => Left(Transient("cannot connect to Telegram", None))
      // Before ReadException, of which it is a kind.
      case _: SttpClientException.TimeoutException => Left(Ambiguous("no answer from Telegram in time"))
      case _: SttpClientException.ReadException    => Left(Ambiguous("no answer from Telegram"))
      case NonFatal(e)                             => Left(Ambiguous(s"request to Telegram failed (${e.getClass.getSimpleName})"))

/** The Bot API's address, and reading its JSON. */
object TelegramApi:

  /** Telegram's own address of the Bot API. */
  val Address = "https://api.telegram.org"

  /** An error answer as `<code> <description>`, or the code alone. */
  private def describe(code: Int, json: Option[ujson.Value]): String =
    json.flatMap(j => Try(j("description").str).toOption).fold(code.toString)(d => s"$code $d")

  private def retryAfter(json: Option[ujson.Value]): Option[FiniteDuration] =
    json.flatMap(j => Try(j("parameters")("retry_after").num.toLong.seconds).toOption)

  /** The ID of a message object, as text. */
  private def messageId(m: ujson.Value): String = m("message_id").num.toLong.toString

  private def update(u: ujson.Value): Update =
    val message = u.obj.get("message").flatMap { m =>
      Try(IncomingMessage(
        fromId      = m("from")("id").num.toLong,
        isBot       = m("from").obj.get("is_bot").exists(_.boolOpt.contains(true)),
        chatId      = m("chat")("id").num.toLong,
        privateChat = m("chat").obj.get("type").flatMap(_.strOpt).contains("private"),
        text        = m.obj.get("text").flatMap(_.strOpt),
        replyTo     = m.obj.get("reply_to_message").flatMap(r => Try(messageId(r)).toOption))).toOption
    }
    Update(u("update_id").num.toLong, message)
