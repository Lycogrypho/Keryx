package it.grypho.scala.keryx
package engine

import core.*
import ox.*

import java.util.concurrent.{ArrayBlockingQueue, ConcurrentHashMap, CountDownLatch}
import scala.util.control.NonFatal

/** The engine's threads (DN7): workers taking deliveries from a bounded queue, and a scheduler
 *  handing them the deferred deliveries that are due. At start it resumes every delivery left
 *  unfinished.
 *  @param deliverer the delivery logic
 *  @param store     the store
 *  @param clock     the clock
 *  @param settings  the engine's figures */
final class Engine(deliverer: Deliverer, store: MessageStore, clock: Clock, settings: EngineSettings):

  private val log      = System.getLogger("keryx.engine")
  private val queue    = ArrayBlockingQueue[DeliveryId](settings.queueCapacity)
  private val inFlight = ConcurrentHashMap.newKeySet[DeliveryId]()
  private val stopped  = CountDownLatch(1)

  /** Hands a delivery to the workers.
   *  @param id the delivery
   *  @return `false` if the queue is full, so the caller defers the delivery instead; `true` if it
   *          was queued or is already queued or running */
  def submit(id: DeliveryId): Boolean =
    if !inFlight.add(id) then true
    else if queue.offer(id) then true
    else
      inFlight.remove(id)
      false

  /** Runs the workers and the scheduler until [[stop]] is called. Blocks. */
  def run(): Unit =
    supervised {
      fork(guarded("resume")(store.pending().filterNot(_.state.isInstanceOf[DeliveryState.Deferred]).foreach(r => enqueue(r.id))))
      for _ <- 1 to settings.workers do fork(work())
      fork(schedule())
      stopped.await()
    }

  /** Makes [[run]] return. Deliveries under way are interrupted and resumed at the next start. */
  def stop(): Unit = stopped.countDown()

  /** Queues a delivery, waiting for room: used where waiting is safe, off the callers' threads. */
  private def enqueue(id: DeliveryId): Unit =
    if inFlight.add(id) then queue.put(id)

  private def work(): Unit =
    while true do
      val id = queue.take()
      try guarded(s"delivery ${id.value}")(deliverer.process(id))
      finally inFlight.remove(id)

  private def schedule(): Unit =
    while true do
      Thread.sleep(settings.tick.toMillis)
      guarded("scheduler")(store.due(clock.now()).foreach(r => enqueue(r.id)))

  /** Runs a step, logging a failure instead of ending the engine. */
  private def guarded(what: String)(step: => Unit): Unit =
    try step
    catch case NonFatal(e) => log.log(System.Logger.Level.ERROR, s"$what failed", e)
