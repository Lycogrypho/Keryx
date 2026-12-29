package it.grypho.scala.keryx
package engine

import scala.concurrent.duration.*

/** The delivery engine's figures (DN7). Every default is a first guess, to measure in use.
 *  @param attemptsPerChannel how many times one channel is tried before failing over
 *  @param backoff            the wait after the first failed attempt; it doubles after each one
 *  @param maxBackoff         the longest wait on one channel; a channel asking for longer is failed over
 *  @param breakerThreshold   how many consecutive failures open a channel's breaker
 *  @param breakerOpenFor     how long an open breaker keeps a channel out before a probe
 *  @param retryInterval      the time between two rounds of the deferred retry
 *  @param retryTtl           how long the deferred retry goes on; zero fails at once when every channel failed
 *  @param mailboxMaxItems    the most unacknowledged items a mailbox holds
 *  @param mailboxMaxBytes    the most bytes a mailbox's items hold
 *  @param workers            how many deliveries run at once
 *  @param queueCapacity      how many deliveries wait for a worker before new ones are deferred
 *  @param tick               how often the scheduler looks for due deferred deliveries
 *  @param maxParts           the most parts a long message is split into on a push channel; 1 cuts it.
 *                            The default holds the largest message the default limits let in
 *  @param noticeInterval     the shortest time between two notices to the admin that the same channel is not
 *                            working */
final case class EngineSettings(attemptsPerChannel: Int = 3,
                                backoff: FiniteDuration = 1.second,
                                maxBackoff: FiniteDuration = 10.seconds,
                                breakerThreshold: Int = 5,
                                breakerOpenFor: FiniteDuration = 1.minute,
                                retryInterval: FiniteDuration = 5.minutes,
                                retryTtl: FiniteDuration = 1.hour,
                                mailboxMaxItems: Int = 1000,
                                mailboxMaxBytes: Long = 10L * 1024 * 1024,
                                workers: Int = 8,
                                queueCapacity: Int = 1000,
                                tick: FiniteDuration = 5.seconds,
                                maxParts: Int = 6,
                                noticeInterval: FiniteDuration = 15.minutes):

  /** The wait after a failed attempt.
   *  @param attempt the failed attempt's number on its channel, from 1
   *  @return `backoff` doubled for each earlier attempt, at most `maxBackoff` */
  def backoffFor(attempt: Int): FiniteDuration =
    val doublings = (attempt - 1).max(0).min(30)
    (backoff * (1L << doublings)).min(maxBackoff)
