package it.grypho.scala.keryx
package telegram

import org.scalatest.flatspec.AnyFlatSpec

import scala.collection.mutable
import scala.concurrent.duration.*

/** F_0012: the long-polling loop (DN14). */
class TelegramPollerTest extends AnyFlatSpec:

  private def update(id: Long): Update = Update(id, None)

  private final class Fixture(answers: Either[String, Seq[Update]]*):
    private val script = mutable.Queue(answers*)
    val offsets = mutable.Buffer.empty[Long]
    val handled = mutable.Buffer.empty[Long]
    val slept   = mutable.Buffer.empty[FiniteDuration]
    val poller = TelegramPoller(
      offset => { offsets += offset; if script.isEmpty then Right(Nil) else script.dequeue() },
      u => { handled += u.id; if u.id == 13 then throw IllegalStateException("boom") },
      retryWait = 5.seconds, sleep = slept += _)

  "a poll" should "handle each update and move the offset past the last one" in {
    val f = Fixture(Right(Seq(update(10), update(11))))
    assert(f.poller.pollOnce())
    assert(f.handled.toSeq == Seq(10, 11))
    f.poller.pollOnce()
    assert(f.offsets.toSeq == Seq(0, 12))
  }

  it should "go on after an update whose handling fails" in {
    val f = Fixture(Right(Seq(update(13), update(14))))
    f.poller.pollOnce()
    assert(f.handled.toSeq == Seq(13, 14))
    f.poller.pollOnce()
    assert(f.offsets.last == 15)
  }

  "a failed poll" should "wait before the next one and keep the offset" in {
    val f = Fixture(Right(Seq(update(10))), Left("502"))
    f.poller.pollOnce()
    assert(!f.poller.pollOnce())
    assert(f.slept.toSeq == Seq(5.seconds))
    f.poller.pollOnce()
    assert(f.offsets.toSeq == Seq(0, 11, 11))
  }

  "the loop" should "end when stopped" in {
    val f = Fixture()
    val t = Thread.ofVirtual().start(() => f.poller.run())
    Thread.sleep(50)
    f.poller.stop()
    t.join(5000)
    assert(!t.isAlive)
  }
