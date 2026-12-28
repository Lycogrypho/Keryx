package it.grypho.scala.keryx
package engine

import scala.concurrent.duration.*

/** The abuse limits' figures (DN8). Every default is a first guess, to measure in use.
 *  @param senderPerMinute     messages a sender may send a minute, to anyone, refused calls included
 *  @param pairPerMinute       messages a sender may send a minute to one recipient
 *  @param duplicateWindow     how long an identical message between the same pair is dropped; zero turns it off
 *  @param maxBodyBytes        the largest message body, in UTF-8 bytes
 *  @param ipPerMinute         HTTP requests an IP address may make a minute (F_0010)
 *  @param authFailures        failed authentications from one IP address that lock it out (F_0010)
 *  @param authWindow          the window those failures are counted in
 *  @param lockoutFor          how long a lockout lasts
 *  @param maxKeys             the most keys a limiter over an open key space keeps
 *  @param ignoredLogPerMinute log lines about ignored requests a minute
 *  @param maxGroupMembers     the most members a group may have, checked when the configuration loads (DN5) */
final case class LimitSettings(senderPerMinute: Int = 30,
                               pairPerMinute: Int = 10,
                               duplicateWindow: FiniteDuration = 10.minutes,
                               maxBodyBytes: Int = 16 * 1024,
                               ipPerMinute: Int = 60,
                               authFailures: Int = 5,
                               authWindow: FiniteDuration = 15.minutes,
                               lockoutFor: FiniteDuration = 15.minutes,
                               maxKeys: Int = 10_000,
                               ignoredLogPerMinute: Int = 10,
                               maxGroupMembers: Int = 20)
