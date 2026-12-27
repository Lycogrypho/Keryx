package it.grypho.scala.keryx
package app

import core.*

import java.security.SecureRandom

/** The JVM's clock. */
object SystemClock extends Clock:

  def now(): Timestamp = Timestamp.ofEpochMilli(System.currentTimeMillis())

/** Message IDs of 128 random bits (DN3).
 *  @param random the source of randomness */
final class RandomIds(random: SecureRandom = SecureRandom()) extends IdGenerator:

  def next(): MessageId =
    val bytes = new Array[Byte](MessageId.Bytes)
    random.nextBytes(bytes)
    MessageId.fromBytes(IArray.unsafeFromArray(bytes))
