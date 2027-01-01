package it.grypho.scala.keryx
package core

import org.scalatest.flatspec.AnyFlatSpec

import scala.concurrent.duration.*

/** F_0004: the value types of the domain model. */
class ModelTest extends AnyFlatSpec:

  "a user alias" should "accept lower-case letters, digits, '_' and '-', starting with a letter" in {
    assert(UserAlias.parse("owner").map(_.value) == Right("owner"))
    assert(UserAlias.parse("agent_7-b").map(_.value) == Right("agent_7-b"))
  }

  it should "be case-insensitive, stored in lower case" in {
    assert(UserAlias.parse("Owner").map(_.value) == Right("owner"))
  }

  it should "refuse an empty, over-long, symbolic or digit-first name" in {
    for bad <- Seq("", "a" * 33, "*", "7up", "has space", "èlan", "a.b") do
      assert(UserAlias.parse(bad).isLeft, bad)
  }

  it should "accept the longest allowed name" in {
    assert(UserAlias.parse("a" * 32).isRight)
  }

  "every channel kind" should "parse back from its name, in any case" in {
    for k <- ChannelKind.values do
      assert(ChannelKind.parse(k.name).contains(k), k)
      assert(ChannelKind.parse(k.name.toUpperCase).contains(k), k)
  }

  "a channel kind" should "refuse an unknown name" in {
    assert(ChannelKind.parse("carrier-pigeon").isEmpty)
  }

  it should "say Telegram is push with a 4096-character limit, and MCP is pull" in {
    assert(ChannelKind.Telegram.mode == ChannelMode.Push)
    assert(ChannelKind.Telegram.textLimit.contains(4096))
    assert(ChannelKind.Mcp.mode == ChannelMode.Pull)
  }

  "a message ID" should "be 32 hex characters made from 16 bytes" in {
    val id = MessageId.fromBytes(IArray.tabulate[Byte](16)(i => (i * 17).toByte))
    assert(id.value == "00112233445566778899aabbccddeeff")
  }

  it should "have a short form of '#' and its first four characters" in {
    val id = MessageId.fromBytes(IArray.tabulate[Byte](16)(i => (i * 17).toByte))
    assert(id.short == "#0011")
  }

  it should "round-trip through parse" in {
    val id = MessageId.fromBytes(IArray.fill[Byte](16)(-1))
    assert(MessageId.parse(id.value).contains(id))
  }

  it should "refuse a wrong length or a non-hex character" in {
    assert(MessageId.parse("abc").isEmpty)
    assert(MessageId.parse("g" * 32).isEmpty)
    assert(MessageId.parse("A" * 32).isEmpty)
    assertThrows[IllegalArgumentException](MessageId.fromBytes(IArray.fill[Byte](15)(0)))
  }

  "a body" should "round-trip text through UTF-8, non-ASCII included" in {
    val text = "Ciao, κῆρυξ — 📬"
    assert(Body.text(text).asText == text)
    assert(Body.text(text).size == text.getBytes("UTF-8").length)
  }

  it should "compare by content" in {
    assert(Body.text("same") == Body.text("same"))
    assert(Body.text("same").hashCode == Body.text("same").hashCode)
    assert(Body.text("one") != Body.text("two"))
  }

  "a delivery outcome" should "be retriable only when transient or ambiguous" in {
    assert(DeliveryOutcome.Transient("timeout", None).retriable)
    assert(DeliveryOutcome.Ambiguous("timeout after send").retriable)
    assert(!DeliveryOutcome.Permanent("blocked").retriable)
    assert(!DeliveryOutcome.Sent().retriable)
  }

  "a delivery state" should "be final when delivered, stored or failed" in {
    import DeliveryState.*
    assert(Seq(Delivered(ChannelKind.Telegram), Stored(ChannelKind.Mcp), Failed("no channel")).forall(_.isFinal))
    assert(Seq(Accepted, Attempting(ChannelKind.Telegram, 1), Deferred(Timestamp.ofEpochMilli(0))).forall(!_.isFinal))
  }

  "a timestamp" should "add a duration and order by time" in {
    val t = Timestamp.ofEpochMilli(1000)
    assert((t + 2.seconds).epochMilli == 3000)
    assert(t.isBefore(t + 1.milli))
    assert(!t.isBefore(t))
  }

  "a user" should "want intermediate feedback by default only when its first channel is pull" in {
    val alias = UserAlias.parse("agent").toOption.getOrElse(fail("alias"))
    val mcp   = ChannelIdentity(ChannelKind.Mcp, "agent")
    val tg    = ChannelIdentity(ChannelKind.Telegram, "42")
    assert(User(alias, List(mcp, tg)).wantsIntermediateFeedback)
    assert(!User(alias, List(tg, mcp)).wantsIntermediateFeedback)
    assert(!User(alias, List(mcp), intermediateFeedback = Some(false)).wantsIntermediateFeedback)
  }
