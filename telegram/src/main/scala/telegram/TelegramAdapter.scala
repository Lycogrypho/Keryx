package it.grypho.scala.keryx
package telegram

import core.*

/** The Telegram channel's outbound side (DN14): one `sendMessage` per attempt.
 *  @param api the Bot API */
final class TelegramAdapter(api: TelegramApi) extends ChannelAdapter:

  val kind: ChannelKind = ChannelKind.Telegram

  def send(to: ChannelIdentity, text: String): DeliveryOutcome = api.sendMessage(to.address, text)
