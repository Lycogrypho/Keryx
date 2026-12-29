package it.grypho.scala.keryx
package telegram

import scala.concurrent.duration.*
import scala.util.control.NonFatal

/** The bot's long-polling loop (DN14): fetches updates from an offset, handles each, and moves the
 *  offset past the last one, which confirms them to Telegram. An update whose handling fails is
 *  logged and skipped. A crash between handling and the next poll redelivers the batch; the
 *  duplicate filter drops a repeated message (F_0009).
 *  @param fetch     one long poll from an offset: `TelegramApi.getUpdates` in use
 *  @param handle    what to do with an update
 *  @param retryWait the wait after a failed poll
 *  @param sleep     how to wait */
final class TelegramPoller(fetch: Long => Either[String, Seq[Update]], handle: Update => Unit,
                           retryWait: FiniteDuration = 5.seconds,
                           sleep: FiniteDuration => Unit = d => Thread.sleep(d.toMillis)):

  private val log = System.getLogger("keryx.telegram")

  @volatile private var offset  = 0L
  @volatile private var stopped = false

  /** Polls once.
   *  @return whether the poll succeeded */
  def pollOnce(): Boolean = fetch(offset) match
    case Right(updates) =>
      updates.foreach { u =>
        try handle(u)
        catch case NonFatal(e) => log.log(System.Logger.Level.ERROR, s"telegram update ${u.id} failed", e)
        offset = offset.max(u.id + 1)
      }
      true
    case Left(reason) =>
      log.log(System.Logger.Level.WARNING, s"telegram poll failed: $reason")
      sleep(retryWait)
      false

  /** Polls until [[stop]]. Blocks; returns within one long poll after `stop`, or at once when its
   *  thread is interrupted. */
  def run(): Unit =
    try while !stopped do pollOnce()
    catch case _: InterruptedException => ()

  /** Makes [[run]] return after the poll under way. */
  def stop(): Unit = stopped = true
