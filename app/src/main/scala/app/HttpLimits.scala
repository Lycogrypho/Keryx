package it.grypho.scala.keryx
package app

import core.Clock
import engine.{IgnoredLog, LimitSettings, Lockout, RateLimiter}
import http.{Admission, ClientLimits}

import scala.concurrent.duration.*

/** The HTTP server's per-address limits (DN8) over the engine's limiters: a rate limit per
 *  address, then the authentication lockout. Both tables are capped at `maxKeys`.
 *  @param settings the limits
 *  @param clock    the clock
 *  @param sink     where the log of ignored requests goes */
final class HttpLimits(settings: LimitSettings, clock: Clock, sink: String => Unit = IgnoredLog.toSystemLogger)
    extends ClientLimits:

  private val perAddress = RateLimiter[String](settings.ipPerMinute, 1.minute, settings.maxKeys, clock)
  private val lockout    = Lockout[String](settings.authFailures, settings.authWindow, settings.lockoutFor,
                                           settings.maxKeys, clock)
  private val log        = IgnoredLog(settings.ignoredLogPerMinute, clock, sink)

  def admit(ip: String): Admission =
    if !perAddress.tryAcquire(ip) then Admission.RateLimited
    else if !lockout.allowed(ip) then Admission.LockedOut
    else Admission.Allowed

  def failed(ip: String): Unit = lockout.failed(ip)

  def succeeded(ip: String): Unit = lockout.succeeded(ip)

  def ignored(what: String): Unit = log.ignored(what)
