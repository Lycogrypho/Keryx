package it.grypho.scala.keryx
package core

import scala.concurrent.duration.FiniteDuration

/** Where a delivery to one recipient stands (DN3). */
enum DeliveryState:
  /** Accepted, not tried yet. */
  case Accepted
  /** Being tried on a channel.
   *  @param channel the channel
   *  @param attempt the attempt's number on that channel, from 1 */
  case Attempting(channel: ChannelKind, attempt: Int)
  /** Every channel failed; waiting for the next round of the deferred retry (DN7).
   *  @param nextAttempt when the next round starts */
  case Deferred(nextAttempt: Timestamp)
  /** Accepted by the channel's network.
   *  @param channel the channel */
  case Delivered(channel: ChannelKind)
  /** Put in the recipient's mailbox. */
  case Stored
  /** Given up.
   *  @param reason why, as told to the sender */
  case Failed(reason: String)

  /** Whether nothing more will happen to this delivery. */
  def isFinal: Boolean = this match
    case Delivered(_) | Stored | Failed(_) => true
    case _                                 => false

/** What one attempt on one channel produced (DN7). */
enum DeliveryOutcome:
  /** Accepted by the channel's network. */
  case Sent
  /** Failed in a way that may pass: a timeout, a reset, a 5xx, a rate limit.
   *  @param reason     what happened
   *  @param retryAfter how long the channel asked to wait, if it said */
  case Transient(reason: String, retryAfter: Option[FiniteDuration])
  /** Failed in a way retrying cannot fix: the user blocked the bot, an unknown address.
   *  @param reason what happened */
  case Permanent(reason: String)
  /** Unknown: the request went out and no answer came. The recipient may have the message.
   *  @param reason what happened */
  case Ambiguous(reason: String)

  /** Whether retrying the same channel can help. */
  def retriable: Boolean = this match
    case Transient(_, _) | Ambiguous(_) => true
    case _                              => false

/** One attempt to deliver, kept with the message so feedback can say what happened (DN3).
 *  @param channel the channel tried
 *  @param number  the attempt's number on that channel, from 1
 *  @param at      when it was made
 *  @param outcome what it produced */
final case class Attempt(channel: ChannelKind, number: Int, at: Timestamp, outcome: DeliveryOutcome)
