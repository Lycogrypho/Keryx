package it.grypho.scala.keryx
package engine

import core.*

/** The [[Relay]] the channels call: routes a message, stores one delivery per recipient and hands
 *  them to the engine; reads and empties mailboxes.
 *  @param router the relay policy
 *  @param store  the store
 *  @param submit hands a delivery to the engine; `false` when the engine's queue is full
 *  @param ids    the source of message IDs
 *  @param clock  the clock */
final class EngineRelay(router: Router, store: MessageStore, submit: DeliveryId => Boolean, ids: IdGenerator,
                        clock: Clock) extends Relay:

  def send(sender: UserAlias, origin: ChannelKind, to: String, via: Option[ChannelKind], text: String,
           inReplyTo: Option[MessageId] = None): Either[String, MessageId] =
    for
      route <- router.route(sender, to, via).left.map(_.message)
      _     <- Either.cond(inReplyTo.forall(store.received(sender, _)), (), EngineRelay.UnknownOriginal)
    yield
      val envelope = Envelope(ids.next(), sender, origin, route.to, via, MessageKind.Message, Body.text(text), None,
                              clock.now(), inReplyTo)
      // All stored, or none (F_0058), before any is submitted: the last delivery of a group to end reports for
      // them all.
      val deliveries = store.acceptAll(envelope, route.destinations.map(_.recipient.alias))
      // A full queue defers a delivery: the scheduler hands it to the workers on its next tick.
      deliveries.filterNot(submit).foreach(store.update(_, DeliveryState.Deferred(clock.now())))
      envelope.id

  def original(reader: UserAlias, channel: ChannelKind, ref: String): Option[Original] =
    store.deliveredAs(reader, channel, ref)

  def recipients(sender: UserAlias): Seq[UserAlias] = router.recipients(sender)

  def groups(sender: UserAlias): Seq[UserAlias] = router.groups(sender)

  def mailbox(owner: UserAlias, channel: ChannelKind, max: Int): Seq[MailboxItem] = store.mailbox(owner, channel, max)

  def acknowledge(owner: UserAlias, channel: ChannelKind, ids: Seq[MessageId]): Int = store.acknowledge(owner, channel, ids)

/** The texts of [[EngineRelay]]. */
object EngineRelay:

  /** The answer to a reply whose sender never received the message it names. */
  val UnknownOriginal: String = "you received no message with that ID to reply to"
