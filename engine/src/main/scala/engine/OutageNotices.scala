package it.grypho.scala.keryx
package engine

import core.*
import core.DeliveryOutcome.*

import scala.collection.mutable
import scala.concurrent.duration.FiniteDuration

/** Tells the admin when a push channel, or one user's webhook, stops working and when it works again (DN7). A
 *  notice is a status whose origin is the channel it is about; the [[Deliverer]] never sends it over that
 *  channel, so none about a webhook goes to the admin's own. It is stored as a delivery already due, so the
 *  engine's scheduler takes it from there.
 *
 *  A channel that flaps is told as not working once per interval at most. What the admin was told is
 *  compared with the breaker after every attempt, not only when it turns, so an outage left untold is
 *  told by the first failure after the interval.
 *  @param admin    who is told
 *  @param store    the store
 *  @param ids      the source of the notices' IDs
 *  @param breakers the channels' circuit breakers
 *  @param interval the shortest time between two notices that the same channel is not working */
final class OutageNotices(admin: User, store: MessageStore, ids: IdGenerator, breakers: Breakers,
                          interval: FiniteDuration):

  /** The services the admin was last told are not working. */
  private val toldDown = mutable.Set.empty[Service]

  /** When the admin was last told that a service is not working. */
  private val lastDown = mutable.Map.empty[Service, Timestamp]

  /** Looks at a service after an attempt on it, once the breakers have recorded the attempt, and
   *  makes a notice if the admin was told otherwise. An admin with no other channel gets none.
   *  @param service the service
   *  @param outcome what the attempt produced
   *  @param now     when */
  def attempted(service: Service, outcome: DeliveryOutcome, now: Timestamp): Unit =
    if admin.channels.exists(_.kind != service.kind) then
      synchronized {
        val open = breakers.isOpen(service)
        if open && !toldDown(service) && lastDown.get(service).forall(t => !now.isBefore(t + interval)) then
          tell(service.kind, s"$service is not working as of ${Render.time(now)}${reason(outcome)}", now)
          toldDown += service
          lastDown(service) = now
        else if !open && toldDown(service) then
          tell(service.kind, s"$service works again as of ${Render.time(now)}", now)
          toldDown -= service
      }

  private def tell(kind: ChannelKind, text: String, now: Timestamp): Unit =
    val notice = Envelope(ids.next(), admin.alias, kind, admin.alias, None, MessageKind.Status, Body.text(text), None, now)
    store.accept(notice, admin.alias, DeliveryState.Deferred(now))

  /** Why an attempt failed, to end a notice with. */
  private def reason(outcome: DeliveryOutcome): String = outcome match
    case Sent(_)              => ""
    case Permanent(reason)    => s": $reason"
    case Transient(reason, _) => s": $reason"
    case Ambiguous(reason)    => s": $reason"
