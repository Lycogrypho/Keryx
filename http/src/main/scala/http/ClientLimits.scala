package it.grypho.scala.keryx
package http

/** Whether a client address may make a request now. */
enum Admission:
  /** It may. */
  case Allowed
  /** It is over its rate limit: a bare 429. */
  case RateLimited
  /** It failed to authenticate too often: a bare 403. */
  case LockedOut

/** The abuse limits the HTTP server applies per client address (DN8). `http` sees only `core`, so
 *  the limits come through this trait; `app` implements it over `engine`'s limiters. */
trait ClientLimits:

  /** Counts a request from an address against its limits.
   *  @param ip the client's address
   *  @return whether the request may go on */
  def admit(ip: String): Admission

  /** Records a failed authentication.
   *  @param ip the client's address */
  def failed(ip: String): Unit

  /** Records a successful authentication, which clears the address's failures.
   *  @param ip the client's address */
  def succeeded(ip: String): Unit

  /** Logs a refused request, within the log's own limit.
   *  @param what what was refused, and from where; never a token */
  def ignored(what: String): Unit
