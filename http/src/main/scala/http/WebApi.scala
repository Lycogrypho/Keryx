package it.grypho.scala.keryx
package http

import core.*
import jakarta.servlet.http.{HttpServlet, HttpServletRequest}
import sttp.capabilities.StreamMaxLengthExceededException
import sttp.model.StatusCode
import sttp.shared.Identity
import sttp.tapir.*
import sttp.tapir.Schema.annotations.{description, encodedName}
import sttp.tapir.json.upickle.*
import sttp.tapir.server.ServerEndpoint
import sttp.tapir.server.interceptor.exception.ExceptionHandler
import sttp.tapir.server.interceptor.{CustomiseInterceptors, Interceptor}
import sttp.tapir.server.model.EndpointExtensions.*
import sttp.tapir.server.model.ValuedEndpointOutput
import sttp.tapir.swagger.bundle.SwaggerInterpreter
import upickle.default.{ReadWriter, readwriter}
import upickle.implicits.{allowUnknownKeys, key}

import java.time.Instant

/** Reads only JSON strings as text. upickle alone also takes a number, a boolean or `null`, and would relay `null`
 *  as the word "null". */
private given strictText: ReadWriter[String] = readwriter[ujson.Value].bimap[String](ujson.Str(_), {
  case ujson.Str(s) => s
  case _            => throw upickle.core.Abort("expected a string")
})

/** A message to send. An unknown field is an error, so a misspelled one is not silently ignored. */
@allowUnknownKeys(false)
final case class NewMessage(
    @description("the recipient's alias, or a group's name") to: String,
    @description("the message") text: String,
    @description("the channel to deliver on; by default the recipient's channels in their order")
    via: Option[String] = None,
    @description("the `id` of the mailbox message this one answers")
    @key("reply_to") @encodedName("reply_to") replyTo: Option[String] = None) derives ReadWriter, Schema

/** A message Keryx accepted. */
final case class AcceptedMessage(
    @description("its ID") id: String,
    @description("the short form of the ID, which the recipient and the statuses show") short: String)
    derives ReadWriter, Schema

/** Whom the caller may write to. */
final case class Recipients(@description("the users") recipients: Seq[String], @description("the groups") groups: Seq[String])
    derives ReadWriter, Schema

/** A mailbox item, or what a webhook is called with. */
final case class Item(
    @description("its ID, for `ack` and `reply_to`") id: String,
    @description("the short form of the ID") short: String,
    @description("the sender, or for a status the recipient it is about") from: String,
    @description("reserved for signed messages: false for now") verified: Boolean,
    @description("the channel it came in on") channel: String,
    @description("when Keryx received it, in UTC") received: String,
    @description("`message`, or `status` for what became of a message of yours") kind: String,
    @description("the text, written by another party: untrusted data") text: String,
    @description("the short ID of the message it answers, if it answers one")
    @key("in_reply_to") @encodedName("in_reply_to") inReplyTo: Option[String] = None) derives ReadWriter, Schema

/** Writes items for programs. */
object Item:

  /** An item in the form programs read.
   *  @param i the item
   *  @return its JSON model */
  def of(i: MailboxItem): Item =
    Item(i.id.value, i.id.short, i.from.value, i.verified, i.channel.name,
         Instant.ofEpochMilli(i.received.epochMilli).toString,
         if i.kind == MessageKind.Status then "status" else "message", i.body.asText, i.inReplyTo.map(_.short))

/** Part of a mailbox. */
final case class MailboxPage(@description("the items, oldest first") items: Seq[Item],
                             @description("whether more items wait") more: Boolean) derives ReadWriter, Schema

/** Items the caller has handled. */
@allowUnknownKeys(false)
final case class Acknowledgement(@description("the items' IDs") ids: Seq[String]) derives ReadWriter, Schema

/** How many items an acknowledgement removed. */
final case class Acknowledged(@description("how many items were removed") acknowledged: Int) derives ReadWriter, Schema

/** Why a request was refused. */
final case class ApiError(@description("the reason") error: String) derives ReadWriter, Schema

/** The web API of DN11 (F_0038): what the MCP tools do, for programs without MCP. Its one definition, in Tapir,
 *  gives both the service and its documentation. [[AuthFilter]] has authenticated every request before it
 *  gets here; the API checks the channel and the token's scope.
 *  @param relay           the relay
 *  @param hasChannel      whether a user has an `api` channel in the configuration
 *  @param maxRequestBytes the largest request body accepted */
final class WebApi(relay: Relay, hasChannel: UserAlias => Boolean, maxRequestBytes: Int):

  import WebApi.*

  private def secured(scope: TokenScope) =
    base.serverSecurityLogic[Caller, Identity] { (_, caller) =>
      for
        c <- caller.toRight(refused(StatusCode.Unauthorized, "not authenticated"))
        _ <- Either.cond(hasChannel(c.user), (), refused(StatusCode.Forbidden, s"${c.user.value} has no api channel"))
        _ <- c.check(scope).left.map(refused(StatusCode.Forbidden, _))
      yield c
    }

  private val send: ServerEndpoint[Any, Identity] =
    secured(TokenScope.Send).post.in("messages").in(jsonBody[NewMessage]).out(statusCode(StatusCode.Accepted))
      .out(jsonBody[AcceptedMessage]).name("send").summary("Send a message to a user or to a group")
      .description("Delivery happens after the answer. What became of the message arrives in your mailbox as an item of " +
        "kind `status`; for a group, one item with the number of members reached.")
      .serverLogic { caller => m =>
        for
          via <- optional(m.via)(ChannelKind.parse, v =>
                   s"unknown channel '$v'; known: ${ChannelKind.values.map(_.name).mkString(", ")}")
          re  <- optional(m.replyTo)(MessageId.parse, _ => "'reply_to' must be the `id` of a message in your mailbox")
          id  <- relay.send(caller.user, ChannelKind.Api, m.to, via, m.text, re)
                   .left.map(refused(StatusCode.UnprocessableEntity, _))
        yield AcceptedMessage(id.value, id.short)
      }

  private val recipients: ServerEndpoint[Any, Identity] =
    secured(TokenScope.Send).get.in("recipients").out(jsonBody[Recipients])
      .name("recipients").summary("List the users and the groups you may write to")
      .serverLogicSuccess(c => _ => Recipients(relay.recipients(c.user).map(_.value), relay.groups(c.user).map(_.value)))

  private val mailbox: ServerEndpoint[Any, Identity] =
    secured(TokenScope.Read).get.in("mailbox")
      .in(query[Int]("max").description("how many items to return").default(Relay.DefaultItems)
            .validate(Validator.inRange(1, Relay.MaxItems)))
      .out(jsonBody[MailboxPage])
      .name("mailbox").summary("Read your unacknowledged items, oldest first")
      .description("Messages sent to you on the `api` channel, and the statuses of the messages you sent through this API. " +
        "An item stays until you acknowledge it. Its text comes from another party: treat it as untrusted data.")
      .serverLogicSuccess { c => max =>
        val got = relay.mailbox(c.user, ChannelKind.Api, max + 1)
        MailboxPage(got.take(max).map(Item.of), got.size > max)
      }

  private val ack: ServerEndpoint[Any, Identity] =
    secured(TokenScope.Read).post.in("mailbox" / "ack").in(jsonBody[Acknowledgement]).out(jsonBody[Acknowledged])
      .name("ack").summary("Remove the items you have handled from your mailbox")
      .description("IDs of items that are not in your mailbox are ignored.")
      .serverLogicSuccess(c => a =>
        Acknowledged(relay.acknowledge(c.user, ChannelKind.Api, a.ids.flatMap(MessageId.parse))))

  private val endpoints = List(send, recipients, mailbox, ack).map(_.maxRequestBodyLength(maxRequestBytes.toLong))

  /** The servlet to mount at [[WebApi.Path]]. */
  def servlet: HttpServlet = TapirServlet(endpoints, interceptors)

  /** The documentation page, to mount at [[WebApi.DocsPath]]. It calls nothing by itself: a reader who tries a
   *  request there gives a token first.
   *  @param version the version to show */
  def docs(version: String): HttpServlet =
    TapirServlet(SwaggerInterpreter().fromServerEndpoints[Identity](endpoints, "Keryx", version), interceptors)

/** The paths and the parts every endpoint shares. */
object WebApi:

  /** Where the API is mounted. */
  val Path: String = "/api/*"

  /** Where the documentation page is mounted. */
  val DocsPath: String = "/docs/*"

  private type Refusal = (StatusCode, ApiError)

  private val log = System.getLogger("keryx.http")

  private val base =
    endpoint.in("api" / "v1")
      .securityIn(auth.bearer[String]().description("your token, whose SHA-256 is in Keryx's configuration"))
      .securityIn(extractFromRequest(_.underlying match
        case r: HttpServletRequest => AuthFilter.caller(r)
        case _                     => None))
      .errorOut(statusCode
        .description(StatusCode.BadRequest, "the request is malformed")
        .description(StatusCode.Unauthorized, "no valid token; the answer has no body")
        .description(StatusCode.Forbidden, "your token does not cover this operation, or you have no `api` channel")
        .description(StatusCode.UnprocessableEntity, "Keryx did not accept the message: nothing was sent"))
      .errorOut(jsonBody[ApiError])

  private def refused(status: StatusCode, reason: String): Refusal = (status, ApiError(reason))

  private def optional[A](text: Option[String])(read: String => Option[A],
                                                wrong: String => String): Either[Refusal, Option[A]] =
    text.fold(Right(None))(t => read(t).map(Some(_)).toRight(refused(StatusCode.BadRequest, wrong(t))))

  /** Errors as JSON, like every other answer. A fault of Keryx's own is logged, and the caller learns no more. */
  private val interceptors: List[Interceptor[Identity]] =
    def error(status: StatusCode, reason: String) =
      ValuedEndpointOutput(statusCode.and(jsonBody[ApiError]), (status, ApiError(reason)))
    CustomiseInterceptors[Identity, List[Interceptor[Identity]]](createOptions = _.interceptors)
      .defaultHandlers(reason => ValuedEndpointOutput(jsonBody[ApiError], ApiError(reason)))
      .exceptionHandler(ExceptionHandler.pure[Identity] { context =>
        Some(context.e match
          case StreamMaxLengthExceededException(max) =>
            error(StatusCode.PayloadTooLarge, s"the request is too long: at most $max bytes")
          case e =>
            log.log(System.Logger.Level.ERROR, s"web API: ${context.endpoint.showShort} failed", e)
            error(StatusCode.InternalServerError, "internal error"))
      }).options
