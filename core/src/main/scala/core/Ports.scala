package it.grypho.scala.keryx
package core

/** The configured users and groups, read by the rest of the code instead of the configuration file
 *  (DN13). */
trait Directory:

  /** Every configured user. */
  def users: Seq[User]

  /** The user with this alias.
   *  @param alias the alias
   *  @return the user, or `None` if no user has it */
  def user(alias: UserAlias): Option[User]

  /** Every configured group. */
  def groups: Seq[Group]

  /** The group with this name.
   *  @param name the name
   *  @return the group, or `None` if no group has it */
  def group(name: UserAlias): Option[Group]

  /** The user an authenticated channel identity belongs to.
   *  @param identity the identity as the channel asserted it
   *  @return the user's alias, or `None` for a stranger */
  def identify(identity: ChannelIdentity): Option[UserAlias]

/** The durable store of messages, deliveries and mailboxes (DN12). One message may have several
 *  deliveries, one per recipient. A mailbox item is a delivery in state `Stored`; a user has
 *  one mailbox per pull channel. */
trait MessageStore:

  /** Records an accepted message for one recipient. A message already stored is kept as it is.
   *  @param envelope  the message
   *  @param recipient the recipient of this delivery
   *  @param state     the delivery's first state, recorded together with the message
   *  @return the new delivery */
  def accept(envelope: Envelope, recipient: UserAlias, state: DeliveryState = DeliveryState.Accepted): DeliveryId

  /** Records an accepted message for several recipients: for all of them, or for none if it fails.
   *  @param envelope   the message
   *  @param recipients the recipients, one delivery each
   *  @return the new deliveries, in state `Accepted`, in the recipients' order */
  def acceptAll(envelope: Envelope, recipients: Seq[UserAlias]): Seq[DeliveryId]

  /** Moves a delivery to a new state.
   *  @param id       the delivery
   *  @param state    its new state
   *  @param deadline the deferred retry's deadline (DN7), replacing the stored one if given */
  def update(id: DeliveryId, state: DeliveryState, deadline: Option[Timestamp] = None): Unit

  /** Adds an attempt to a delivery's history.
   *  @param id      the delivery
   *  @param attempt the attempt */
  def recordAttempt(id: DeliveryId, attempt: Attempt): Unit

  /** A delivery with its message and its history.
   *  @param id the delivery
   *  @return the record, or `None` if there is no such delivery */
  def delivery(id: DeliveryId): Option[DeliveryRecord]

  /** Every delivery of a message, in the order accepted: one, or one per member of a group.
   *  @param id the message
   *  @return the records, none for an unknown message */
  def deliveriesOf(id: MessageId): Seq[DeliveryRecord]

  /** The deliveries neither final nor deferred, oldest first, for the engine to resume at start (DN7). The
   *  deferred ones come from [[due]]. */
  def unfinished(): Seq[DeliveryId]

  /** The deferred deliveries whose next round has come.
   *  @param now the current time
   *  @return the deliveries, earliest first */
  def due(now: Timestamp): Seq[DeliveryId]

  /** The unacknowledged items of a mailbox, oldest first.
   *  @param owner   the mailbox's user
   *  @param channel its pull channel
   *  @param max     the most items to return
   *  @return the items */
  def mailbox(owner: UserAlias, channel: ChannelKind, max: Int): Seq[MailboxItem]

  /** Removes items from a mailbox.
   *  @param owner   the mailbox's user
   *  @param channel its pull channel
   *  @param ids     the items' IDs; those of another mailbox and unknown ones are ignored
   *  @return how many items were removed */
  def acknowledge(owner: UserAlias, channel: ChannelKind, ids: Seq[MessageId]): Int

  /** How full a mailbox is, for its caps.
   *  @param owner   the mailbox's user
   *  @param channel its pull channel
   *  @return its unacknowledged items and their bytes */
  def mailboxUsage(owner: UserAlias, channel: ChannelKind): MailboxUsage

  /** The message, not a status, that a channel delivered to a recipient under its own ID.
   *  @param recipient who received it
   *  @param channel   the channel
   *  @param ref       the channel's ID of the message, as `DeliveryOutcome.Sent` gave it
   *  @return the message, or `None` if that recipient received none under this ID */
  def deliveredAs(recipient: UserAlias, channel: ChannelKind, ref: String): Option[Original]

  /** Whether a message, not a status, was addressed to a recipient, acknowledged or not.
   *  @param recipient the recipient
   *  @param id        the message */
  def received(recipient: UserAlias, id: MessageId): Boolean

  /** Deletes old messages that are finished with, each with its deliveries and their attempts. A message stays
   *  while one of its deliveries is unfinished, or waits in a mailbox unacknowledged.
   *  @param before only messages received before this time are deleted
   *  @param max    the most messages to delete
   *  @return how many messages were deleted */
  def purge(before: Timestamp, max: Int): Int

/** What the channels' inbound sides call: relaying a message, and a pull user's mailbox (DN3). The
 *  MCP and Telegram modules see only `core`, so this port is their way into the engine. */
trait Relay:

  /** Accepts a message for relaying.
   *  @param sender    the sender, already identified
   *  @param origin    the channel the request came in on
   *  @param to        the user or group as the sender wrote it
   *  @param via       the channel the sender asked for, if any
   *  @param text      the message
   *  @param inReplyTo the message it answers, if any; the sender must have received it
   *  @return the message's ID, or the error text for the sender */
  def send(sender: UserAlias, origin: ChannelKind, to: String, via: Option[ChannelKind], text: String,
           inReplyTo: Option[MessageId] = None): Either[String, MessageId]

  /** The message a native reply on a channel refers to.
   *  @param reader  who replies: only a message this user received is found
   *  @param channel the channel
   *  @param ref     the channel's own ID of the message replied to
   *  @return the message, or `None` if Keryx does not know it */
  def original(reader: UserAlias, channel: ChannelKind, ref: String): Option[Original]

  /** The recipients a sender may address, in alias order.
   *  @param sender the sender
   *  @return the recipients */
  def recipients(sender: UserAlias): Seq[UserAlias]

  /** The groups a sender may address, in name order.
   *  @param sender the sender
   *  @return the groups' names */
  def groups(sender: UserAlias): Seq[UserAlias]

  /** The unacknowledged items of a mailbox, oldest first.
   *  @param owner   the mailbox's user
   *  @param channel its pull channel
   *  @param max     the most items to return
   *  @return the items */
  def mailbox(owner: UserAlias, channel: ChannelKind, max: Int): Seq[MailboxItem]

  /** Removes items from a mailbox.
   *  @param owner   the mailbox's user
   *  @param channel its pull channel
   *  @param ids     the items' IDs; those of another mailbox and unknown ones are ignored
   *  @return how many items were removed */
  def acknowledge(owner: UserAlias, channel: ChannelKind, ids: Seq[MessageId]): Int

/** How much of a mailbox one reading returns, for every pull channel. */
object Relay:

  /** How many items by default. */
  val DefaultItems: Int = 20

  /** The most items. */
  val MaxItems: Int = 100

/** The outbound side of a push channel read by people: one call per attempt, blocking, in direct style (DN15). */
trait ChannelAdapter:

  /** The channel this adapter serves. */
  def kind: ChannelKind

  /** Tries once to deliver a text.
   *  @param to   the recipient's address on this channel
   *  @param text the text, already within the channel's limit
   *  @return what the attempt produced; never throws for a delivery failure */
  def send(to: ChannelIdentity, text: String): DeliveryOutcome

/** The outbound side of a push channel read by programs, which get the message's fields and not a text (DN11). */
trait ItemAdapter:

  /** The channel this adapter serves. */
  def kind: ChannelKind

  /** Tries once to deliver an item.
   *  @param to   the recipient's address on this channel
   *  @param item the message or status
   *  @return what the attempt produced; never throws for a delivery failure */
  def send(to: ChannelIdentity, item: MailboxItem): DeliveryOutcome

/** Secrets by name, kept outside the configuration (DN13). */
trait SecretStore:

  /** The secret with this name.
   *  @param name the name the configuration uses
   *  @return the secret, or `None` if none has that name */
  def secret(name: String): Option[String]

/** The current time, replaceable in tests. */
trait Clock:

  /** The current time. */
  def now(): Timestamp

/** New message IDs, from a source of randomness the platform provides (DN15). */
trait IdGenerator:

  /** A new, random message ID. */
  def next(): MessageId
