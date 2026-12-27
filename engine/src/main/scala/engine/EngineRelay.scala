package it.grypho.scala.keryx
package engine

import core.*

/** The [[Relay]] the channels call: routes a message, stores one delivery for it and hands it to
 *  the engine; reads and empties mailboxes.
 *  @param router the relay policy
 *  @param store  the store
 *  @param submit hands a delivery to the engine; `false` when the engine's queue is full
 *  @param ids    the source of message IDs
 *  @param clock  the clock */
final class EngineRelay(router: Router, store: MessageStore, submit: DeliveryId => Boolean, ids: IdGenerator,
                        clock: Clock) extends Relay:

  def send(sender: UserAlias, origin: ChannelKind, to: String, via: Option[ChannelKind],
           text: String): Either[String, MessageId] =
    router.route(sender, to, via).left.map(_.message).map { route =>
      val envelope = Envelope(ids.next(), sender, origin, route.recipient.alias, via, MessageKind.Message,
                              Body.text(text), None, clock.now())
      val delivery = store.accept(envelope, route.recipient.alias)
      // A full queue defers the delivery: the scheduler hands it to the workers on its next tick.
      if !submit(delivery) then store.update(delivery, DeliveryState.Deferred(clock.now()))
      envelope.id
    }

  def recipients(sender: UserAlias): Seq[UserAlias] = router.recipients(sender)

  def mailbox(owner: UserAlias, max: Int): Seq[MailboxItem] = store.mailbox(owner, max)

  def acknowledge(owner: UserAlias, ids: Seq[MessageId]): Int = store.acknowledge(owner, ids)
