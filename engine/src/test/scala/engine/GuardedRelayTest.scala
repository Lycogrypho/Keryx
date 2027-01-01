package it.grypho.scala.keryx
package engine

import core.*
import org.scalatest.flatspec.AnyFlatSpec
import testkit.*

import scala.collection.mutable
import scala.concurrent.duration.*

/** F_0009: the limits applied to every message a channel hands to the relay (DN8). */
class GuardedRelayTest extends AnyFlatSpec:

  private def alias(s: String): UserAlias = UserAlias.parse(s).fold(e => fail(e), identity)

  private val agent = alias("agent")
  private val owner = alias("owner")
  private val other = alias("other")

  /** A relay that accepts everything for the recipients it lists, and records what reached it. */
  private final class Inner extends Relay:
    val sent = mutable.Buffer.empty[(UserAlias, String, String)]
    var refusing = false
    /** Runs once, while the next message is being accepted. */
    var meanwhile: () => Unit = () => ()
    private val ids = CountingIds()
    def send(sender: UserAlias, origin: ChannelKind, to: String, via: Option[ChannelKind],
             text: String, inReplyTo: Option[MessageId] = None): Either[String, MessageId] =
      val now = meanwhile
      meanwhile = () => ()
      now()
      if refusing then Left("the recipient has no telegram channel")
      else if (recipients(sender) ++ groups(sender)).exists(_.value == to) then
        sent += ((sender, to, text))
        Right(ids.next())
      else Left(RouteError.UnknownRecipientText)
    def original(reader: UserAlias, channel: ChannelKind, ref: String): Option[Original] =
      Option.when(ref == "77")(Original(CountingIds.id(7), reader))
    def recipients(sender: UserAlias): Seq[UserAlias] = Seq(other, owner)
    def groups(sender: UserAlias): Seq[UserAlias] = Seq(alias("team"))
    def mailbox(owner: UserAlias, channel: ChannelKind, max: Int): Seq[MailboxItem] = Nil
    def acknowledge(owner: UserAlias, channel: ChannelKind, ids: Seq[MessageId]): Int = ids.size

  private val settings = LimitSettings(senderPerMinute = 5, pairPerMinute = 3, duplicateWindow = 10.minutes,
                                       maxBodyBytes = 10)

  private def guarded(s: LimitSettings = settings): (GuardedRelay, Inner, ManualClock) =
    val inner = Inner()
    val clock = ManualClock()
    (GuardedRelay(inner, s, clock), inner, clock)

  private def send(r: Relay, to: String, text: String, from: UserAlias = agent) =
    r.send(from, ChannelKind.Mcp, to, None, text)

  "the guard" should "pass a message within every limit" in {
    val (relay, inner, _) = guarded()
    assert(send(relay, "owner", "hi").isRight)
    assert(inner.sent.toSeq == Seq((agent, "owner", "hi")))
  }

  it should "refuse an empty message and one over the body cap, in bytes" in {
    val (relay, inner, _) = guarded()
    assert(send(relay, "owner", "  ").left.exists(_.contains("empty")))
    assert(send(relay, "owner", "è" * 6).left.exists(_.contains("10 bytes")))
    assert(inner.sent.isEmpty)
  }

  it should "limit a sender over all its recipients, counting refused calls too" in {
    val (relay, inner, _) = guarded()
    (1 to 4).foreach(i => send(relay, "ghost", s"probe $i"))
    assert(send(relay, "owner", "hi").isRight)
    assert(send(relay, "other", "hi").left.exists(_.contains("too many")))
    assert(inner.sent.size == 1)
  }

  it should "limit a sender towards one recipient more strictly" in {
    val (relay, _, _) = guarded()
    (1 to 3).foreach(i => assert(send(relay, "owner", s"m$i").isRight))
    assert(send(relay, "owner", "m4").left.exists(_.contains("too many")))
    assert(send(relay, "other", "m4").isRight)
  }

  it should "limit a sender towards a group, and drop its duplicates, as towards one recipient" in {
    val (relay, inner, _) = guarded()
    assert(send(relay, "team", "m1").isRight)
    assert(send(relay, "team", "m1").left.exists(_.contains("duplicate")))
    assert(send(relay, "team", "m2").isRight)
    assert(send(relay, "team", "m3").left.exists(_ == "too many messages to team, try again later"))
    assert(inner.sent.size == 2)
  }

  it should "keep each sender's limits apart" in {
    val (relay, _, _) = guarded()
    (1 to 3).foreach(i => send(relay, "owner", s"m$i"))
    assert(send(relay, "owner", "m4", from = other).isRight)
  }

  it should "drop a message identical to one relayed between the same pair within the window" in {
    val (relay, inner, clock) = guarded()
    assert(send(relay, "owner", "ping").isRight)
    assert(send(relay, "owner", "ping").left.exists(_.contains("duplicate")))
    assert(send(relay, "other", "ping").isRight)
    clock.advance(10.minutes)
    assert(send(relay, "owner", "ping").isRight)
    assert(inner.sent.size == 3)
  }

  it should "drop an identical message that comes while the first is being accepted (F_0051)" in {
    val (relay, inner, _) = guarded()
    var second: Either[String, MessageId] = Right(CountingIds.id(99))
    inner.meanwhile = () => second = send(relay, "owner", "ping")
    assert(send(relay, "owner", "ping").isRight)
    assert(second.left.exists(_.contains("duplicate")))
    assert(inner.sent.size == 1)
  }

  it should "not count as relayed a message whose acceptance failed (F_0051)" in {
    val (relay, inner, _) = guarded()
    inner.meanwhile = () => throw IllegalStateException("the store failed, as the test asked")
    intercept[IllegalStateException](send(relay, "owner", "ping"))
    assert(send(relay, "owner", "ping").isRight)
  }

  it should "take the same answer to two messages as two messages" in {
    val (relay, _, _) = guarded()
    def yes(to: Int) = relay.send(agent, ChannelKind.Mcp, "owner", None, "yes", Some(CountingIds.id(to)))
    assert(yes(1).isRight)
    assert(yes(2).isRight)
    assert(yes(1).left.exists(_.contains("duplicate")))
  }

  it should "not count as relayed a message the relay refused" in {
    val (relay, inner, _) = guarded()
    inner.refusing = true
    assert(send(relay, "owner", "ping").isLeft)
    inner.refusing = false
    assert(send(relay, "owner", "ping").isRight)
  }

  it should "give an unknown recipient the relay's uniform error, not a limit's" in {
    val (relay, _, _) = guarded(settings.copy(pairPerMinute = 1))
    send(relay, "ghost", "a")
    assert(send(relay, "ghost", "b") == Left(RouteError.UnknownRecipientText))
  }

  it should "pass mailbox calls through" in {
    val (relay, _, _) = guarded()
    assert(relay.recipients(agent) == Seq(other, owner))
    assert(relay.groups(agent).map(_.value) == Seq("team"))
    assert(relay.acknowledge(agent, ChannelKind.Mcp, Seq(CountingIds.id(1))) == 1)
    assert(relay.original(agent, ChannelKind.Telegram, "77").contains(Original(CountingIds.id(7), agent)))
  }
