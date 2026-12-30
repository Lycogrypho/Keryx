package it.grypho.scala.keryx
package engine

import core.*

import java.nio.charset.StandardCharsets.UTF_8
import java.security.MessageDigest
import java.util.HexFormat
import scala.collection.mutable
import scala.concurrent.duration.FiniteDuration

/** A rate limit per key: a token bucket of `capacity` tokens refilled over `period`, kept as the
 *  time the bucket is full again (the generic cell rate algorithm), in whole milliseconds. Its table
 *  is capped: idle keys are purged, and a new key is refused while the table is full of busy ones.
 *  @param capacity how many calls a key may make at once
 *  @param period   how long a key's empty bucket takes to refill
 *  @param maxKeys  the most keys kept
 *  @param clock    the clock */
final class RateLimiter[K](capacity: Int, period: FiniteDuration, maxKeys: Int, clock: Clock):

  private val burst    = period.toMillis
  private val interval = (burst / capacity).max(1L)
  /** Per key, when its bucket is full again, in epoch milliseconds. */
  private val fullAt = mutable.Map.empty[K, Long]

  /** Takes one token for a key.
   *  @param key the key
   *  @return `true` if the call may go ahead */
  def tryAcquire(key: K): Boolean = synchronized {
    val now = clock.now().epochMilli
    if !fullAt.contains(key) && fullAt.size >= maxKeys then fullAt.filterInPlace((_, t) => t > now)
    if !fullAt.contains(key) && fullAt.size >= maxKeys then false
    else
      val next = fullAt.getOrElse(key, now).max(now) + interval
      if next - now > burst then false
      else
        fullAt(key) = next
        true
  }

  /** How many keys are kept. */
  def size: Int = synchronized(fullAt.size)

/** A lockout per key: `maxFailures` failures within `window` lock the key for `lockFor`; a success
 *  clears it. Its table is capped: a new key's failure is not tracked while the table is full of
 *  live entries, and the rate limit in front of it is the backstop.
 *  @param maxFailures the failures that lock a key
 *  @param window      the window they are counted in
 *  @param lockFor     how long a lock lasts
 *  @param maxKeys     the most keys kept
 *  @param clock       the clock */
final class Lockout[K](maxFailures: Int, window: FiniteDuration, lockFor: FiniteDuration, maxKeys: Int,
                       clock: Clock):

  private final case class Entry(failures: Int, first: Timestamp, lockedUntil: Option[Timestamp]):
    def expired(now: Timestamp): Boolean =
      lockedUntil.fold(!now.isBefore(first + window))(until => !now.isBefore(until))

  private val entries = mutable.Map.empty[K, Entry]

  private def live(key: K, now: Timestamp): Option[Entry] = entries.get(key).filterNot(_.expired(now))

  /** Whether a key may try to authenticate.
   *  @param key the key */
  def allowed(key: K): Boolean = synchronized {
    live(key, clock.now()).forall(_.lockedUntil.isEmpty)
  }

  /** Records a failed authentication.
   *  @param key the key */
  def failed(key: K): Unit = synchronized {
    val now = clock.now()
    if !entries.contains(key) && entries.size >= maxKeys then entries.filterInPlace((_, e) => !e.expired(now))
    if entries.contains(key) || entries.size < maxKeys then
      live(key, now) match
        case Some(Entry(_, _, Some(_))) => ()
        case Some(e) =>
          val n = e.failures + 1
          entries(key) = e.copy(failures = n, lockedUntil = Option.when(n >= maxFailures)(now + lockFor))
        case None =>
          entries(key) = Entry(1, now, Option.when(maxFailures <= 1)(now + lockFor))
  }

  /** Records a successful authentication, which clears the key's failures.
   *  @param key the key */
  def succeeded(key: K): Unit = synchronized {
    if live(key, clock.now()).forall(_.lockedUntil.isEmpty) then entries.remove(key)
  }

  /** How many keys are kept. */
  def size: Int = synchronized(entries.size)

/** Recognises a message identical to one relayed between the same sender and recipient within a
 *  window, which breaks loops between automated users (DN8). Keeps a SHA-256 of each body, never
 *  the body. Pairs are bounded by the configuration, and each pair's hashes by its rate limit.
 *  @param window how long a body counts; zero turns the filter off
 *  @param clock  the clock */
final class DuplicateFilter(window: FiniteDuration, clock: Clock):

  private val seen = mutable.Map.empty[(UserAlias, UserAlias), mutable.Map[String, Timestamp]]

  private def digest(body: String): String =
    HexFormat.of.formatHex(MessageDigest.getInstance("SHA-256").digest(body.getBytes(UTF_8)))

  private def fresh(pair: (UserAlias, UserAlias), now: Timestamp): mutable.Map[String, Timestamp] =
    val hashes = seen.getOrElseUpdate(pair, mutable.Map.empty)
    hashes.filterInPlace((_, at) => now.isBefore(at + window))
    hashes

  /** Claims a body as relayed between the pair, unless it is one within the window already. Asking and
   *  recording are one step, so of two identical messages at once only one passes (F_0051).
   *  @param sender    the sender
   *  @param recipient the recipient
   *  @param body      the message
   *  @return `false` for a duplicate */
  def claim(sender: UserAlias, recipient: UserAlias, body: String): Boolean = synchronized {
    window.length <= 0 || {
      val now    = clock.now()
      val hashes = fresh((sender, recipient), now)
      val hash   = digest(body)
      val isNew  = !hashes.contains(hash)
      if isNew then hashes(hash) = now
      isNew
    }
  }

  /** Gives back a claim whose message was not relayed after all.
   *  @param sender    the sender
   *  @param recipient the recipient
   *  @param body      the message */
  def release(sender: UserAlias, recipient: UserAlias, body: String): Unit = synchronized {
    seen.get((sender, recipient)).foreach(_.remove(digest(body)))
  }

/** The log of ignored requests (strangers, `is_bot` senders): at most `perMinute` lines a minute,
 *  then one count of the lines left out, so a flood cannot fill the disk.
 *  @param perMinute the most lines a minute
 *  @param clock     the clock
 *  @param sink      where the lines go */
final class IgnoredLog(perMinute: Int, clock: Clock, sink: String => Unit = IgnoredLog.toSystemLogger):

  private val limiter    = RateLimiter[Unit](perMinute, scala.concurrent.duration.Duration(1, "minute"), 1, clock)
  private var suppressed = 0L

  /** Notes an ignored request.
   *  @param what who sent it, over which channel; never the message */
  def ignored(what: String): Unit = synchronized {
    if limiter.tryAcquire(()) then
      val more = if suppressed > 0 then s" (and $suppressed more not logged)" else ""
      suppressed = 0
      sink(s"ignored: $what$more")
    else suppressed += 1
  }

/** The default sink of [[IgnoredLog]]. */
object IgnoredLog:

  private val log = System.getLogger("keryx.ignored")

  /** Writes a line to the `keryx.ignored` logger.
   *  @param line the line */
  def toSystemLogger(line: String): Unit = log.log(System.Logger.Level.INFO, line)
