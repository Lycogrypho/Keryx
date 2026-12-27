package it.grypho.scala.keryx
package core

/** The configured users, read by the rest of the code instead of the configuration file (DN13). */
trait Directory:

  /** Every configured user. */
  def users: Seq[User]

  /** The user with this alias.
   *  @param alias the alias
   *  @return the user, or `None` if no user has it */
  def user(alias: UserAlias): Option[User]

  /** The user an authenticated channel identity belongs to.
   *  @param identity the identity as the channel asserted it
   *  @return the user's alias, or `None` for a stranger */
  def identify(identity: ChannelIdentity): Option[UserAlias]

/** The durable store of messages and mailboxes (DN12). Its full shape is set by F_0007. */
trait MessageStore:

  /** Records an accepted message.
   *  @param envelope the message */
  def save(envelope: Envelope): Unit

  /** The unacknowledged items of a mailbox, oldest first.
   *  @param owner the mailbox's user
   *  @param max   the most items to return
   *  @return the items */
  def mailbox(owner: UserAlias, max: Int): Seq[MailboxItem]

  /** Removes items from a mailbox.
   *  @param owner the mailbox's user
   *  @param ids   the items' IDs; unknown ones are ignored
   *  @return how many items were removed */
  def acknowledge(owner: UserAlias, ids: Seq[MessageId]): Int

/** A push channel's outbound side: one call per attempt, blocking, in direct style (DN15). */
trait ChannelAdapter:

  /** The channel this adapter serves. */
  def kind: ChannelKind

  /** Tries once to deliver a text.
   *  @param to   the recipient's address on this channel
   *  @param text the text, already within the channel's limit
   *  @return what the attempt produced; never throws for a delivery failure */
  def send(to: ChannelIdentity, text: String): DeliveryOutcome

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
