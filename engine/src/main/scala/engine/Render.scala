package it.grypho.scala.keryx
package engine

import core.*

import java.time.Instant
import scala.annotation.tailrec

/** A relayed message as a push channel takes it.
 *  @param parts the texts to send, in order, each within the channel's limit
 *  @param cut   whether the end of the message was left out */
final case class Rendered(parts: List[String], cut: Boolean)

/** The texts Keryx sends: a relayed message, a status, and their fit to a channel's limit. */
object Render:

  /** What marks a text cut to fit. */
  val Ellipsis: String = "…"

  /** What starts a status sent over a push channel, so it is not taken for a user's message. */
  val StatusPrefix: String = ChatCommand.ReplyPrefix

  /** A message as a push channel shows it: its short ID, its sender and the message it answers, if
   *  any, then the text; a status with its prefix. A message beyond the channel's limit is split
   *  into numbered parts, each with the same header: `#a1b2 anna (1/3): ...`.
   *  @param envelope the message
   *  @param kind     the channel, for its limit
   *  @param maxParts the most parts, from 1; what does not fit in them is cut
   *  @return the parts */
  def message(envelope: Envelope, kind: ChannelKind, maxParts: Int): Rendered = envelope.kind match
    case MessageKind.Status => Rendered(List(status(envelope.body.asText, kind)), cut = false)
    case MessageKind.Message =>
      val header = s"${envelope.id.short} ${envelope.sender.value}${envelope.inReplyTo.fold("")(o => s" (re ${o.short})")}"
      val text   = envelope.body.asText
      val whole  = s"$header: $text"
      kind.textLimit.filter(whole.length > _) match
        case None                         => Rendered(List(whole), cut = false)
        case Some(limit) if maxParts <= 1 => Rendered(List(fit(whole, Some(limit))), cut = true)
        case Some(limit) =>
          // Two characters at least, so a surrogate pair always fits and every part moves on.
          val room          = (limit - s"$header ($maxParts/$maxParts): ".length).max(2)
          val (chunks, cut) = split(text, room, maxParts, Nil)
          Rendered(chunks.zipWithIndex.map((c, i) => s"$header (${i + 1}/${chunks.size}): $c"), cut)

  /** A text in chunks of at most `room` characters, at most `max` of them, and whether it was cut. */
  @tailrec
  private def split(text: String, room: Int, max: Int, done: List[String]): (List[String], Boolean) =
    if text.length <= room then ((text :: done).reverse, false)
    else if done.size == max - 1 then ((fit(text, Some(room)) :: done).reverse, true)
    else
      val at = breakAt(text, room)
      split(text.substring(at), room, max, text.substring(0, at) :: done)

  /** Where a chunk ends: after the last line end in its last quarter, else after the last space
   *  there, else at its full length, never inside a surrogate pair. */
  private def breakAt(text: String, room: Int): Int =
    Seq('\n', ' ').map(c => text.lastIndexOf(c, room - 1) + 1).find(_ >= room * 3 / 4)
      .getOrElse(if text.charAt(room - 1).isHighSurrogate then room - 1 else room)

  /** A status as a push channel shows it.
   *  @param text the status
   *  @param kind the channel
   *  @return the text, prefixed and within the limit */
  def status(text: String, kind: ChannelKind): String = fit(StatusPrefix + text, kind.textLimit)

  /** A text cut to a limit, ending with an ellipsis when cut, never in the middle of a surrogate pair.
   *  @param text  the text
   *  @param limit the most characters, if any
   *  @return the text as it is when it fits, else cut */
  def fit(text: String, limit: Option[Int]): String = limit match
    case Some(max) if text.length > max =>
      val cut  = (max - Ellipsis.length).max(0)
      val safe = if cut > 0 && text.charAt(cut - 1).isHighSurrogate then cut - 1 else cut
      text.substring(0, safe) + Ellipsis
    case _ => text

  /** A time as people read it in a status: ISO 8601 in UTC.
   *  @param t the time
   *  @return e.g. `2026-12-27T10:15:30Z` */
  def time(t: Timestamp): String = Instant.ofEpochMilli(t.epochMilli).toString
