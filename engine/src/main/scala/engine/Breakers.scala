package it.grypho.scala.keryx
package engine

import core.*
import core.DeliveryOutcome.*

import scala.collection.mutable
import scala.concurrent.duration.FiniteDuration

/** What one breaker guards: a channel's network, the same for every user, or one user's webhook, which fails
 *  on its own (DN7).
 *  @param kind  the channel
 *  @param owner the webhook's user; `None` for the other channels */
final case class Service(kind: ChannelKind, owner: Option[UserAlias] = None):

  /** How the log and the admin's notices name it. */
  override def toString: String = owner.fold(kind.name)(o => s"the ${kind.name} of ${o.value}")

/** Finds the [[Service]] behind a channel. */
object Service:

  /** The service a user is reached through.
   *  @param kind the channel
   *  @param user the user
   *  @return the service */
  def of(kind: ChannelKind, user: UserAlias): Service = Service(kind, Option.when(kind == ChannelKind.Webhook)(user))

/** A breaker's turn, worth a log line. */
enum BreakerChange:
  /** The service failed too often and is kept out.
   *  @param service the service */
  case Opened(service: Service)
  /** The service works again.
   *  @param service the service */
  case Closed(service: Service)

/** Where one service's breaker stands. */
enum BreakerState:
  /** The service is used.
   *  @param failures its consecutive transient or ambiguous failures */
  case Closed(failures: Int)
  /** The service is kept out.
   *  @param until when a probe may try it again */
  case Open(until: Timestamp)

/** The breaker's rules, pure. */
object BreakerState:

  /** The state after an attempt. A sent or a permanent outcome shows the service works; a transient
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

/** The circuit breakers of every service (DN7), shared by the engine's workers.
 *  @param threshold how many consecutive failures open a breaker
 *  @param openFor   how long an open breaker keeps its service out */
final class Breakers(threshold: Int, openFor: FiniteDuration):

  private val states = mutable.Map.empty[Service, BreakerState]

  private def state(service: Service): BreakerState = states.getOrElse(service, BreakerState.Closed(0))

  /** Whether a service may be tried: its breaker is closed, or open long enough for a probe.
   *  @param service the service
   *  @param now     the current time */
  def allows(service: Service, now: Timestamp): Boolean = synchronized {
    state(service) match
      case BreakerState.Closed(_)   => true
      case BreakerState.Open(until) => !now.isBefore(until)
  }

  /** Whether a service's breaker is open, even if a probe may try it by now.
   *  @param service the service */
  def isOpen(service: Service): Boolean = synchronized {
    state(service) match
      case BreakerState.Closed(_) => false
      case BreakerState.Open(_)   => true
  }

  /** Records an attempt's outcome.
   *  @param service the service
   *  @param outcome what the attempt produced
   *  @param now     when
   *  @return the breaker's turn, if it turned */
  def record(service: Service, outcome: DeliveryOutcome, now: Timestamp): Option[BreakerChange] = synchronized {
    val before = state(service)
    val after  = BreakerState.next(before, outcome, now, threshold, openFor)
    states(service) = after
    (before, after) match
      case (BreakerState.Closed(_), BreakerState.Open(_)) => Some(BreakerChange.Opened(service))
      case (BreakerState.Open(_), BreakerState.Closed(_)) => Some(BreakerChange.Closed(service))
      case _                                              => None
  }
