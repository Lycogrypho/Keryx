package it.grypho.scala.keryx
package http

import jakarta.servlet.http.{HttpServlet, HttpServletRequest, HttpServletResponse}
import sttp.capabilities.{StreamMaxLengthExceededException, Streams}
import sttp.model.{HasHeaders, Header, Method, QueryParams, Uri}
import sttp.monad.{IdentityMonad, MonadError}
import sttp.shared.Identity
import sttp.tapir.capabilities.NoStreams
import sttp.tapir.model.{ConnectionInfo, ServerRequest}
import sttp.tapir.server.ServerEndpoint
import sttp.tapir.server.interceptor.{Interceptor, RequestResult}
import sttp.tapir.server.interpreter.{BodyListener, PrepareServerEndpoints, RawValue, RequestBody, ServerInterpreter,
  ToResponseBody}
import sttp.tapir.{AttributeKey, AttributeMap, CodecFormat, InputStreamRange, RawBodyType, WebSocketBodyOutput}

import java.io.{ByteArrayInputStream, InputStream}
import java.net.InetSocketAddress
import java.nio.charset.Charset
import scala.jdk.CollectionConverters.*
import scala.util.{Success, Try}

/** Serves Tapir endpoints from a servlet, so the web API shares Keryx's one Jetty with MCP (DN11). Tapir has
 *  no servlet backend of its own. Bodies are texts, bytes and resources: no streams, files, multipart forms
 *  or web sockets, which no endpoint here uses.
 *  @param endpoints    the endpoints
 *  @param interceptors what runs around them, such as the handling of errors */
final class TapirServlet(endpoints: List[ServerEndpoint[Any, Identity]], interceptors: List[Interceptor[Identity]])
    extends HttpServlet:

  private given MonadError[Identity] = IdentityMonad

  private given BodyListener[Identity, InputStream] = new BodyListener[Identity, InputStream]:
    def onComplete(body: InputStream)(cb: Try[Unit] => Identity[Unit]): Identity[InputStream] =
      cb(Success(()))
      body

  private val interpreter =
    ServerInterpreter[Any, Identity, InputStream, NoStreams](PrepareServerEndpoints[Any, Identity](endpoints),
                                                             TapirServlet.ReadBody, TapirServlet.WriteBody, interceptors, _ => ())

  override def service(request: HttpServletRequest, response: HttpServletResponse): Unit =
    TapirServlet.uriOf(request) match
      case None =>
        AuthFilter.discardBody(request, response)
        response.setStatus(HttpServletResponse.SC_BAD_REQUEST)
        response.setContentLength(0)
      case Some(uri) => serve(TapirServlet.Request(request, uri), request, response)

  private def serve(call: ServerRequest, request: HttpServletRequest, response: HttpServletResponse): Unit =
    val result = interpreter(call)
    AuthFilter.discardBody(request, response)
    result match
      case RequestResult.Failure(_) => response.setStatus(HttpServletResponse.SC_NOT_FOUND)
      case RequestResult.Response(answer, _) =>
        response.setStatus(answer.code.code)
        answer.headers.foreach(h => response.addHeader(h.name, h.value))
        answer.body.foreach { in =>
          try in.transferTo(response.getOutputStream) finally in.close()
        }

/** The pieces Tapir's interpreter needs from a servlet container. */
object TapirServlet:

  /** A request's address, if it is well formed: the container lets through some that are not (F_0073). */
  private def uriOf(servlet: HttpServletRequest): Option[Uri] =
    Try(Uri.unsafeParse(servlet.getRequestURI + Option(servlet.getQueryString).fold("")("?" + _))).toOption

  private final case class Request(servlet: HttpServletRequest, uri: Uri, attributes: AttributeMap = AttributeMap.Empty)
      extends ServerRequest:
    def protocol: String = servlet.getProtocol
    def connectionInfo: ConnectionInfo =
      ConnectionInfo(Some(InetSocketAddress.createUnresolved(servlet.getLocalAddr, servlet.getLocalPort)),
                     Some(InetSocketAddress.createUnresolved(servlet.getRemoteAddr, servlet.getRemotePort)),
                     Some(servlet.isSecure))
    def underlying: Any = servlet
    def pathSegments: List[String] = uri.pathSegments.segments.map(_.v).filter(_.nonEmpty).toList
    def queryParameters: QueryParams = uri.params
    def method: Method = Method.unsafeApply(servlet.getMethod)
    def headers: Seq[Header] =
      for name <- servlet.getHeaderNames.asScala.toSeq; value <- servlet.getHeaders(name).asScala.toSeq
      yield Header.unsafeApply(name, value)
    def attribute[T](k: AttributeKey[T]): Option[T] = attributes.get(k)
    def attribute[T](k: AttributeKey[T], v: T): ServerRequest = copy(attributes = attributes.put(k, v))
    def withUnderlying(underlying: Any): ServerRequest = underlying match
      case s: HttpServletRequest => copy(servlet = s)
      case other                 => throw IllegalArgumentException(s"not a servlet request: $other")

  private def unsupported(what: Any): Nothing = throw UnsupportedOperationException(s"not served here: $what")

  private object ReadBody extends RequestBody[Identity, NoStreams]:
    val streams: Streams[NoStreams] = NoStreams
    def toRaw[R](request: ServerRequest, kind: RawBodyType[R], maxBytes: Option[Long]): RawValue[R] =
      def in: InputStream = request.underlying match
        case s: HttpServletRequest => s.getInputStream
        case other                 => unsupported(other)
      def bytes: Array[Byte] = maxBytes.fold(in.readAllBytes()) { max =>
        // One byte more than allowed is enough to know, and the rest is never held in memory.
        val read = in.readNBytes(math.min(max + 1, Int.MaxValue.toLong).toInt)
        if read.length > max then throw StreamMaxLengthExceededException(max) else read
      }
      kind match
        case RawBodyType.StringBody(charset) =>
          RawValue(String(bytes, RequestBody.requestCharset(request).getOrElse(charset)))
        case RawBodyType.ByteArrayBody => RawValue(bytes)
        case other                     => unsupported(other)
    def toStream(request: ServerRequest, maxBytes: Option[Long]): streams.BinaryStream = unsupported("a stream")

  private object WriteBody extends ToResponseBody[InputStream, NoStreams]:
    val streams: Streams[NoStreams] = NoStreams
    def fromRawValue[R](v: R, headers: HasHeaders, format: CodecFormat, kind: RawBodyType[R]): InputStream =
      (kind, v) match
        case (RawBodyType.StringBody(charset), s: String)               => ByteArrayInputStream(s.getBytes(charset))
        case (RawBodyType.ByteArrayBody, b: Array[Byte])                => ByteArrayInputStream(b)
        case (RawBodyType.InputStreamBody, in: InputStream)             => in
        case (RawBodyType.InputStreamRangeBody, in: InputStreamRange)   =>
          in.range.fold(in.inputStream())(r => ByteArrayInputStream(in.inputStreamFromRangeStart().readNBytes(r.contentLength.toInt)))
        case (other, _) => unsupported(other)
    def fromStreamValue(v: streams.BinaryStream, headers: HasHeaders, format: CodecFormat,
                        charset: Option[Charset]): InputStream = unsupported("a stream")
    def fromWebSocketPipe[REQ, RESP](pipe: streams.Pipe[REQ, RESP],
                                     o: WebSocketBodyOutput[streams.Pipe[REQ, RESP], REQ, RESP, ?, NoStreams]): InputStream =
      unsupported("a web socket")
