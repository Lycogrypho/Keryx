package it.grypho.scala.keryx
package http

import core.*
import jakarta.servlet.http.{HttpServletRequest, HttpServletResponse}
import jakarta.servlet.{Filter, FilterChain, ServletRequest, ServletResponse}

/** The filter in front of every servlet (DN4, DN8): the per-address limit (a bare 429), the
 *  lockout (a bare 403), then the bearer token (a bare 401). Bare means no body, so a stranger
 *  learns nothing. An authenticated request carries its user to the servlet.
 *  @param auth   the token check
 *  @param limits the per-address limits */
final class AuthFilter(auth: TokenAuth, limits: ClientLimits) extends Filter:

  override def doFilter(request: ServletRequest, response: ServletResponse, chain: FilterChain): Unit =
    (request, response) match
      case (req: HttpServletRequest, resp: HttpServletResponse) =>
        val ip = req.getRemoteAddr
        limits.admit(ip) match
          case Admission.RateLimited =>
            limits.ignored(s"http 429 for $ip")
            AuthFilter.bare(resp, 429)
          case Admission.LockedOut =>
            limits.ignored(s"http 403 for $ip, locked out")
            AuthFilter.bare(resp, HttpServletResponse.SC_FORBIDDEN)
          case Admission.Allowed =>
            auth.authenticate(Option(req.getHeader("Authorization"))) match
              case Some(user) =>
                limits.succeeded(ip)
                req.setAttribute(AuthFilter.UserAttribute, user.value)
                chain.doFilter(req, resp)
              case None =>
                limits.failed(ip)
                limits.ignored(s"http 401 for $ip")
                resp.setHeader("WWW-Authenticate", "Bearer")
                AuthFilter.bare(resp, HttpServletResponse.SC_UNAUTHORIZED)
      case _ => chain.doFilter(request, response)

/** Reads what [[AuthFilter]] leaves on a request. */
object AuthFilter:

  /** The request attribute holding the authenticated user's alias. */
  val UserAttribute: String = "it.grypho.scala.keryx.user"

  /** The user [[AuthFilter]] authenticated.
   *  @param request the request
   *  @return the user, or `None` if the request did not pass the filter */
  def user(request: HttpServletRequest): Option[UserAlias] =
    Option(request.getAttribute(UserAttribute)).collect { case s: String => s }.flatMap(UserAlias.parse(_).toOption)

  private def bare(resp: HttpServletResponse, status: Int): Unit =
    resp.setStatus(status)
    resp.setContentLength(0)
