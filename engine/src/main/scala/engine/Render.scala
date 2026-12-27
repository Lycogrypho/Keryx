package it.grypho.scala.keryx
package engine

import core.*

import java.time.Instant

/** The texts Keryx sends: a relayed message, a status, and their fit to a channel's limit. */
object Render:

  /** What marks a text cut to fit. */
  val Ellipsis: String = "…"

  /** What starts a status sent over a push channel, so it is not taken for a user's message. */
  val StatusPrefix: String = ChatCommand.ReplyPrefix

  /** A message as a push channel shows it: its short ID, its sender and the message it answers, if
   *  any, then the text; a status with its prefix.
   *  @param envelope the message
   *  @param kind     the channel, for its limit
   *  @return the text, within the limit */
  def message(envelope: Envelope, kind: ChannelKind): String =
    val text = envelope.kind match
      case MessageKind.Message =>
        val re = envelope.inReplyTo.fold("")(o => s" (re ${o.short})")
        s"${envelope.id.short} ${envelope.sender.value}$re: ${envelope.body.asText}"
      case MessageKind.Status  => StatusPrefix + envelope.body.asText
    fit(text, kind.textLimit)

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
