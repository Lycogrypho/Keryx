package it.grypho.scala.keryx
package telegram

import core.*
import core.DeliveryOutcome.*
import org.scalatest.flatspec.AnyFlatSpec
import sttp.client4.*
import sttp.client4.testing.{BackendStub, ResponseStub}
import sttp.model.StatusCode

import scala.collection.mutable
import scala.concurrent.duration.*

/** F_0012: the two Bot API calls and how their failures are classified (DN7, DN14). */
class TelegramApiTest extends AnyFlatSpec:

  private val token = "123:SECRET-token"

  /** An API over a stub that records each request and answers with `answer`. */
  private final class Stubbed(answer: GenericRequest[?, ?] => (String, Int)):
    val requests = mutable.Buffer.empty[GenericRequest[?, ?]]
    val api = TelegramApi(token, BackendStub.synchronous.whenRequestMatchesPartial { case r =>
      requests += r
      val (body, code) = answer(r)
      ResponseStub.adjust(body, StatusCode(code))
    })

    def body(i: Int): ujson.Value = requests(i).body match
      case StringBody(s, _, _) => ujson.read(s)
      case other               => fail(s"not a text body: $other")

  private def failing(e: GenericRequest[?, ?] => Exception): TelegramApi =
    TelegramApi(token, BackendStub.synchronous.whenRequestMatchesPartial { case r => throw e(r) })

  "sendMessage" should "post the chat and the text to the bot's endpoint, and report it sent" in {
    val s = Stubbed(_ => ("""{"ok":true,"result":{"message_id":7}}""", 200))
    assert(s.api.sendMessage("1001", "hi") == Sent(Some("7")))
    assert(s.requests.head.uri.toString == s"https://api.telegram.org/bot$token/sendMessage")
    assert(s.body(0) == ujson.Obj("chat_id" -> 1001, "text" -> "hi"))
  }

  it should "report a message sent even when the answer names no message ID" in {
    assert(Stubbed(_ => ("ok", 200)).api.sendMessage("1001", "hi") == Sent(None))
  }

  it should "report a 403 (the user blocked the bot) and a 400 as permanent" in {
    val blocked = Stubbed(_ => ("""{"ok":false,"error_code":403,"description":"Forbidden: bot was blocked by the user"}""", 403))
    assert(blocked.api.sendMessage("1001", "hi") == Permanent("403 Forbidden: bot was blocked by the user"))
    val bad = Stubbed(_ => ("""{"ok":false,"error_code":400,"description":"Bad Request: chat not found"}""", 400))
    assert(bad.api.sendMessage("1001", "hi").isInstanceOf[Permanent])
  }

  it should "report a 429 as transient, with the wait Telegram asks for" in {
    val s = Stubbed(_ => ("""{"ok":false,"error_code":429,"description":"Too Many Requests: retry after 7","parameters":{"retry_after":7}}""", 429))
    assert(s.api.sendMessage("1001", "hi") == Transient("429 Too Many Requests: retry after 7", Some(7.seconds)))
  }

  it should "report a server error, even without a JSON body, as transient" in {
    val s = Stubbed(_ => ("<html>Bad Gateway</html>", 502))
    assert(s.api.sendMessage("1001", "hi") == Transient("502", None))
  }

  it should "report a refused connection as transient and a lost answer as ambiguous" in {
    assert(failing(r => SttpClientException.ConnectException(r, java.net.ConnectException("refused")))
      .sendMessage("1001", "hi").isInstanceOf[Transient])
    assert(failing(r => SttpClientException.ReadException(r, java.net.SocketTimeoutException("read timed out")))
      .sendMessage("1001", "hi").isInstanceOf[Ambiguous])
    assert(failing(r => SttpClientException.TimeoutException(r, java.net.http.HttpTimeoutException("request timed out")))
      .sendMessage("1001", "hi") == Ambiguous("no answer from Telegram in time"))
  }

  it should "never pass on the token, which is in the URL" in {
    val outcomes = Seq(
      failing(r => SttpClientException.ConnectException(r, java.net.ConnectException(s"refused ${r.uri}"))),
      failing(r => SttpClientException.ReadException(r, java.io.IOException(s"lost ${r.uri}"))),
      failing(r => IllegalStateException(s"odd ${r.uri}"))
    ).map(_.sendMessage("1001", "hi"))
    outcomes.foreach(o => assert(!o.toString.contains("SECRET"), o))
  }

  "getUpdates" should "long-poll from the offset and read the messages" in {
    val s = Stubbed(_ => ("""{"ok":true,"result":[
      {"update_id":10,"message":{"message_id":1,"from":{"id":1001,"is_bot":false},"chat":{"id":1001,"type":"private"},"text":"/who"}},
      {"update_id":11,"message":{"message_id":2,"from":{"id":2002,"is_bot":true},"chat":{"id":-5,"type":"group"}}},
      {"update_id":12,"edited_message":{}}]}""", 200))
    val updates = s.api.getUpdates(10, 30).fold(e => fail(e), identity)
    assert(updates == Seq(
      Update(10, Some(IncomingMessage(1001, isBot = false, 1001, privateChat = true, Some("/who")))),
      Update(11, Some(IncomingMessage(2002, isBot = true, -5, privateChat = false, None))),
      Update(12, None)))
    val params = s.requests.head.uri.params.toMap
    assert(params.get("offset").contains("10"))
    assert(params.get("timeout").contains("30"))
    assert(s.requests.head.uri.path.last == "getUpdates")
  }

  it should "read which message a native reply answers" in {
    val s = Stubbed(_ => ("""{"ok":true,"result":[
      {"update_id":10,"message":{"message_id":9,"from":{"id":1001,"is_bot":false},"chat":{"id":1001,"type":"private"},
       "reply_to_message":{"message_id":7,"text":"#0001 agent: hi"},"text":"yes"}}]}""", 200))
    assert(s.api.getUpdates(10, 30).map(_.flatMap(_.message).map(_.replyTo)) == Right(Seq(Some("7"))))
  }

  it should "report a failed poll without the token" in {
    val s = Stubbed(_ => ("""{"ok":false,"error_code":401,"description":"Unauthorized"}""", 401))
    assert(s.api.getUpdates(0, 30) == Left("401 Unauthorized"))
    val lost = failing(r => SttpClientException.ConnectException(r, java.net.ConnectException(s"refused ${r.uri}")))
    assert(lost.getUpdates(0, 30).left.exists(!_.contains("SECRET")))
  }
