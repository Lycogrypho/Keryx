package it.grypho.scala.keryx
package engine

import core.*
import core.DeliveryOutcome.*

import scala.collection.mutable
import scala.concurrent.duration.FiniteDuration

/** A breaker's turn, worth a log line. */
enum BreakerChange:
  /** The channel failed too often and is kept out.
   *  @param kind the channel */
  case Opened(kind: ChannelKind)
  /** The channel works again.
   *  @param kind the channel */
  case Closed(kind: ChannelKind)

/** Where one channel's breaker stands. */
enum BreakerState:
  /** The channel is used.
   *  @param failures its consecutive transient or ambiguous failures */
  case Closed(failures: Int)
  /** The channel is kept out.
   *  @param until when a probe may try it again */
  case Open(until: Timestamp)

/** The breaker's rules, pure. */
object BreakerState:

  /** The state after an attempt. A sent or a permanent outcome shows the channel works; a transient
   *  or an ambiguous one counts, and a failed probe keeps the breaker open for another period.
   *  @param state     the state before
   *  @param outcome   the attempt's outcome
   *  @param now       when it happened
   *  @param threshold how many consecutive failures open the breaker
   *  @param openFor   how long it stays open
   *  @return the state after */
  def next(state: BreakerState, outcome: DeliveryOutcome, now: Timestamp, threshold: Int,
           openFor: FiniteDuration): BreakerState =
    (outcome, state) match
      case (Sent(_) | Permanent(_), _)            => Closed(0)
      case (_, Closed(f)) if f + 1 < threshold => Closed(f + 1)
      case _                                   => Open(now + openFor)

/** The circuit breakers of every channel (DN7), shared by the engine's workers.
 *  @param threshold how many consecutive failures open a breaker
 *  @param openFor   how long an open breaker keeps its channel out */
final class Breakers(threshold: Int, openFor: FiniteDuration):

  private val states = mutable.Map.empty[ChannelKind, BreakerState]

  private def state(kind: ChannelKind): BreakerState = states.getOrElse(kind, BreakerState.Closed(0))

  /** Whether a channel may be tried: its breaker is closed, or open long enough for a probe.
   *  @param kind the channel
   *  @param now  the current time */
  def allows(kind: ChannelKind, now: Timestamp): Boolean = synchronized {
    state(kind) match
      case BreakerState.Closed(_)   => true
      case BreakerState.Open(until) => !now.isBefore(until)
  }

  /** Whether a channel's breaker is open, even if a probe may try it by now.
   *  @param kind the channel */
  def isOpen(kind: ChannelKind): Boolean = synchronized {
    state(kind) match
      case BreakerState.Closed(_) => false
      case BreakerState.Open(_)   => true
  }

  /** Records an attempt's outcome.
   *  @param kind    the channel
   *  @param outcome what the attempt produced
   *  @param now     when
   *  @return the breaker's turn, if it turned */
  def record(kind: ChannelKind, outcome: DeliveryOutcome, now: Timestamp): Option[BreakerChange] = synchronized {
    val before = state(kind)
    val after  = BreakerState.next(before, outcome, now, threshold, openFor)
    states(kind) = after
    (before, after) match
      case (BreakerState.Closed(_), BreakerState.Open(_)) => Some(BreakerChange.Opened(kind))
      case (BreakerState.Open(_), BreakerState.Closed(_)) => Some(BreakerChange.Closed(kind))
      case _                                              => None
  }
