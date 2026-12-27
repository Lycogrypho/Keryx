package it.grypho.scala.keryx
package app

import org.scalatest.flatspec.AnyFlatSpec

/** F_0036: the clock and the IDs the running program uses. */
class PlatformTest extends AnyFlatSpec:

  "the system clock" should "tell the current time" in {
    val before = System.currentTimeMillis()
    val now    = SystemClock.now().epochMilli
    assert(now >= before && now <= System.currentTimeMillis())
  }

  "random IDs" should "be 32 hex characters and differ" in {
    val ids = RandomIds()
    val all = Seq.fill(1000)(ids.next().value)
    assert(all.forall(_.matches("[0-9a-f]{32}")))
    assert(all.distinct.size == all.size)
  }
