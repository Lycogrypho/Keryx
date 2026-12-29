package it.grypho.scala.keryx
package testkit

import scala.concurrent.duration.*

/** Waiting for what another thread does. */
object Eventually:

  /** Waits until a condition holds.
   *  @param within    how long at most
   *  @param condition the condition, asked again and again
   *  @return whether it held in time */
  def eventually(within: FiniteDuration = 30.seconds)(condition: => Boolean): Boolean =
    val deadline = System.nanoTime() + within.toNanos
    var held     = condition
    while !held && System.nanoTime() < deadline do
      Thread.sleep(20)
      held = condition
    held
