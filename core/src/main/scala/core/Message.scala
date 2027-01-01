package it.grypho.scala.keryx
package core

import java.nio.charset.StandardCharsets.UTF_8
import scala.concurrent.duration.FiniteDuration

/** A message's identity: 128 random bits as 32 lower-case hex characters. */
opaque type MessageId = String

/** Builds and reads [[MessageId]] values. */
object MessageId:

  /** How many random bytes make an ID. */
  val Bytes: Int = 16

  /** How many characters of the ID its short form shows. */
  val ShortLength: Int = 4

  private val Hex = "0123456789abcdef"

  /** The ID made of these bytes.
   *  @param bytes exactly [[Bytes]] bytes, random
   *  @return the ID
   *  @throws IllegalArgumentException for any other number of bytes */
  def fromBytes(bytes: IArray[Byte]): MessageId =
    require(bytes.length == Bytes, s"a message ID takes $Bytes bytes, not ${bytes.length}")
    bytes.iterator.map(b => s"${Hex((b >> 4) & 0xf)}${Hex(b & 0xf)}").mkString

  /** An ID from its text form.
   *  @param text 32 lower-case hex characters
   *  @return the ID, or `None` if the text is not one */
  def parse(text: String): Option[MessageId] =
    Option.when(text.length == Bytes * 2 && text.forall(Hex.contains))(text)

  extension (id: MessageId)
    /** The ID as text. */
    def value: String = id

    /** The short form shown to people, `#` and the first four characters, e.g. `#a1b2`. It lets a
     *  recipient recognise a duplicate (DN7); it is not unique. */
    def short: String = "#" + id.take(ShortLength)

/** A message body as opaque bytes, so it can later be encrypted without changing the store (DN9).
 *  Compared by content. Its `toString` shows only the size, so a log never carries a message.
 *  @param data the bytes */
final class Body private (private val data: IArray[Byte]):

  /** The bytes. */
  def bytes: IArray[Byte] = data

  /** The size in bytes. */
  def size: Int = data.length

  /** The body read as UTF-8 text. */
  def asText: String = String(IArray.genericWrapArray(data).toArray, UTF_8)

  override def equals(other: Any): Boolean = other match
    case that: Body => data.sameElements(that.data)
    case _          => false

  override def hashCode: Int = data.foldLeft(1)((h, b) => 31 * h + b)

  override def toString: String = s"Body($size bytes)"

/** Builds [[Body]] values. */
object Body:

  /** A body holding text.
   *  @param text the text
   *  @return the body, UTF-8 encoded */
  def text(text: String): Body = Body(IArray.unsafeFromArray(text.getBytes(UTF_8)))

  /** A body holding bytes as they are.
   *  @param bytes the bytes
   *  @return the body */
  def bytes(bytes: IArray[Byte]): Body = Body(bytes)

/** A signature over a message, for the later cryptography (DN9).
 *  @param keyId the signing key's ID
 *  @param value the signature, Base64 */
final case class Signature(keyId: String, value: String)

/** A point in time, in milliseconds since the epoch. `java.time` is not used because `core` stays
 *  free of JVM-only APIs (DN15). */
opaque type Timestamp = Long

/** Builds and reads [[Timestamp]] values. */
object Timestamp:

  /** The timestamp at this many milliseconds since the epoch.
   *  @param millis milliseconds since 1970-01-01T00:00Z
   *  @return the timestamp */
  def ofEpochMilli(millis: Long): Timestamp = millis

  /** Timestamps in time order. */
  given Ordering[Timestamp] = Ordering.Long

  extension (t: Timestamp)
    /** Milliseconds since the epoch. */
    def epochMilli: Long = t

    /** The timestamp a duration later.
     *  @param d the duration
     *  @return the later timestamp */
    def +(d: FiniteDuration): Timestamp = t + d.toMillis

    /** Whether this timestamp comes strictly before another.
     *  @param other the other timestamp
     *  @return `true` if this one is earlier */
    def isBefore(other: Timestamp): Boolean = t < other

/** What a stored item is: a relayed message, or a status Keryx reports. */
enum MessageKind:
  /** A message from a user. */
  case Message
  /** A delivery status from Keryx to the sender, or a notice to the admin that a channel stopped
   *  working or works again (DN7). */
  case Status

/** A message as Keryx accepted it.
 *  @param id        the message's ID
 *  @param sender    who sent it
 *  @param origin    the channel it came in on; for an outage notice, the channel it is about
 *  @param to        the user or group addressed; each delivery has its own recipient
 *  @param via       the channel the sender asked for, if any
 *  @param kind      a message or a status
 *  @param body      the content
 *  @param signature the sender's signature, if any (DN9)
 *  @param received  when Keryx accepted it
 *  @param inReplyTo the message it answers, if it is a reply (DN6) */
final case class Envelope(id: MessageId, sender: UserAlias, origin: ChannelKind, to: UserAlias,
                          via: Option[ChannelKind], kind: MessageKind, body: Body,
                          signature: Option[Signature], received: Timestamp, inReplyTo: Option[MessageId] = None):

  /** The message as a program receives it. */
  def item: MailboxItem = MailboxItem(id, sender, false, origin, received, kind, body, inReplyTo)

/** The relayed message a reply refers to (DN6).
 *  @param id     its ID
 *  @param sender who sent it, and gets the reply */
final case class Original(id: MessageId, sender: UserAlias)

/** An item waiting in a pull user's mailbox, or sent to a webhook, as the program receives it (DN10, DN11).
 *  @param id       the message's ID
 *  @param from     the sender
 *  @param verified whether the sender's identity was verified beyond the channel's own (DN9)
 *  @param channel  the channel the message came in on
 *  @param received when Keryx accepted it
 *  @param kind     a message or a status
 *  @param body     the content, untrusted (DN8)
 *  @param inReplyTo the message it answers, if it is a reply */
final case class MailboxItem(id: MessageId, from: UserAlias, verified: Boolean, channel: ChannelKind,
                             received: Timestamp, kind: MessageKind, body: Body, inReplyTo: Option[MessageId] = None)
