package it.grypho.scala.keryx
package http

import core.*
import jakarta.servlet.http.{HttpServletRequest, HttpServletResponse}
import jakarta.servlet.{Filter, FilterChain, ServletRequest, ServletResponse}

import scala.util.Try

/** The filter in front of every servlet (DN4, DN8): the per-address limit (a bare 429), the
 *  lockout (a bare 403), then the bearer token (a bare 401). Bare means no body, so a stranger
 *  learns nothing. An authenticated request carries its caller to the servlet.
 *  @param auth   the token check
 *  @param limits the per-address limits
 *  @param open   the path specifications of the servlets that need no token, as they are mounted */
final class AuthFilter(auth: TokenAuth, limits: ClientLimits, open: Set[String] = Set.empty) extends Filter:

  override def doFilter(request: ServletRequest, response: ServletResponse, chain: FilterChain): Unit =
    (request, response) match
      case (req: HttpServletRequest, resp: HttpServletResponse) =>
        val ip = req.getRemoteAddr
        limits.admit(ip) match
          case Admission.RateLimited =>
            limits.ignored(s"http 429 for $ip")
            AuthFilter.bare(req, resp, 429)
          case Admission.LockedOut =>
            limits.ignored(s"http 403 for $ip, locked out")
            AuthFilter.bare(req, resp, HttpServletResponse.SC_FORBIDDEN)
          // The container says which servlet will answer, so no odd path can pass for an open one.
          case Admission.Allowed if open(req.getHttpServletMapping.getPattern) => chain.doFilter(req, resp)
          case Admission.Allowed =>
            auth.authenticate(Option(req.getHeader("Authorization"))) match
              case Some(caller) =>
                limits.succeeded(ip)
                req.setAttribute(AuthFilter.CallerAttribute, caller)
                chain.doFilter(req, resp)
              case None =>
                limits.failed(ip)
                limits.ignored(s"http 401 for $ip")
                resp.setHeader("WWW-Authenticate", "Bearer")
                AuthFilter.bare(req, resp, HttpServletResponse.SC_UNAUTHORIZED)
      case _ => chain.doFilter(request, response)

/** Reads what [[AuthFilter]] leaves on a request. */
object AuthFilter:

  private val CallerAttribute = "it.grypho.scala.keryx.caller"

  /** Whom [[AuthFilter]] authenticated.
   *  @param request the request
   *  @return the user with the token's scope, or `None` if the request did not pass the filter */
  def caller(request: HttpServletRequest): Option[Caller] =
    Option(request.getAttribute(CallerAttribute)).collect { case c: Caller => c }

  /** The most bytes of a refused request's body that are read and thrown away. */
  private[http] val MaxDiscarded: Int = 64 * 1024

  /** Reads what is left of a request's body, before the answer to a request refused without reading it. Otherwise
   *  Jetty closes the connection when the body comes late: the client may lose the answer, or fail its next request
   *  on a connection it was told is kept. A body beyond [[MaxDiscarded]] is not read, and the answer says that the
   *  connection closes.
   *  @param req  the request
   *  @param resp its answer, not yet written */
  private[http] def discardBody(req: HttpServletRequest, resp: HttpServletResponse): Unit =
    val length  = req.getContentLengthLong
    val hasBody = length > 0 || req.getHeader("Transfer-Encoding") != null
    def readToItsEnd: Boolean =
      length <= MaxDiscarded &&
        Try(req.getInputStream.readNBytes(MaxDiscarded + 1).length <= MaxDiscarded).getOrElse(false)
    if hasBody && !readToItsEnd then resp.setHeader("Connection", "close")

  private def bare(req: HttpServletRequest, resp: HttpServletResponse, status: Int): Unit =
    discardBody(req, resp)
    resp.setStatus(status)
    resp.setContentLength(0)
