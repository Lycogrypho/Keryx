package it.grypho.scala.keryx
package mcp

import core.*
import io.modelcontextprotocol.json.McpJsonDefaults
import org.scalatest.flatspec.AnyFlatSpec
import testkit.*

import scala.collection.mutable
import scala.jdk.CollectionConverters.*

/** F_0011: the four MCP tools over the relay (DN10), without the SDK's transport. */
class McpToolsTest extends AnyFlatSpec:

  private def alias(s: String): UserAlias = UserAlias.parse(s).fold(e => fail(e), identity)

  private val agent = alias("agent")
  private val owner = alias("owner")

  /** A relay that records the calls and answers from fixed data. */
  private final class FakeRelay(answer: Either[String, MessageId] = Right(CountingIds.id(1)),
                                items: Seq[MailboxItem] = Nil) extends Relay:
    val sent  = mutable.Buffer.empty[(UserAlias, ChannelKind, String, Option[ChannelKind], String)]
    val asked = mutable.Buffer.empty[Int]
    val acked = mutable.Buffer.empty[Seq[MessageId]]
    val replied = mutable.Buffer.empty[Option[MessageId]]
    def send(sender: UserAlias, origin: ChannelKind, to: String, via: Option[ChannelKind],
             text: String, inReplyTo: Option[MessageId] = None): Either[String, MessageId] =
      sent += ((sender, origin, to, via, text))
      replied += inReplyTo
      answer
    def original(reader: UserAlias, channel: ChannelKind, ref: String): Option[Original] = None
    def recipients(sender: UserAlias): Seq[UserAlias] = Seq(agent, owner)
    def groups(sender: UserAlias): Seq[UserAlias] = if sender == agent then Seq(alias("team")) else Nil
    def mailbox(who: UserAlias, channel: ChannelKind, max: Int): Seq[MailboxItem] =
      asked += max
      items.take(max)
    def acknowledge(who: UserAlias, channel: ChannelKind, ids: Seq[MessageId]): Int =
      acked += ids
      ids.size

  private def item(n: Int, text: String): MailboxItem =
    MailboxItem(CountingIds.id(n), owner, false, ChannelKind.Telegram, Timestamp.ofEpochMilli(0), MessageKind.Message,
                Body.text(text))

  private def json(text: String): Map[String, Any] =
    McpJsonDefaults.getMapper.readValue(text, classOf[java.util.Map[String, Any]]).asScala.toMap

  private def error(a: ToolAnswer): String =
    assert(a.isError, a)
    a.text

  "send" should "relay a message and answer with its short ID" in {
    val relay = FakeRelay()
    val a     = McpTools(relay).call("send", Caller(agent), Map("to" -> "owner", "text" -> "hi"))
    assert(a == ToolAnswer("accepted #0001", isError = false))
    assert(relay.sent.toSeq == Seq((agent, ChannelKind.Mcp, "owner", None, "hi")))
  }

  it should "take the channel to use" in {
    val relay = FakeRelay()
    McpTools(relay).call("send", Caller(agent), Map("to" -> "owner", "text" -> "hi", "via" -> "Telegram"))
    assert(relay.sent.head._4.contains(ChannelKind.Telegram))
  }

  it should "take the message it answers, by its ID" in {
    val relay = FakeRelay()
    val tools = McpTools(relay)
    val args  = Map("to" -> "owner", "text" -> "yes")
    tools.call("send", Caller(agent), args)
    tools.call("send", Caller(agent), args + ("reply_to" -> CountingIds.id(7).value))
    assert(relay.replied.toSeq == Seq(None, Some(CountingIds.id(7))))
    assert(error(tools.call("send", Caller(agent), args + ("reply_to" -> "#0007"))).contains("reply_to"))
    assert(error(tools.call("send", Caller(agent), args + ("reply_to" -> Integer.valueOf(7)))).contains("reply_to"))
    assert(relay.sent.size == 2)
  }

  it should "refuse an unknown channel, a missing or non-text argument and an unknown argument" in {
    val tools = McpTools(FakeRelay())
    assert(error(tools.call("send", Caller(agent), Map("to" -> "owner", "text" -> "hi", "via" -> "fax"))).contains("fax"))
    assert(error(tools.call("send", Caller(agent), Map("to" -> "owner"))).contains("text"))
    assert(error(tools.call("send", Caller(agent), Map("to" -> Integer.valueOf(3), "text" -> "hi"))).contains("to"))
    assert(error(tools.call("send", Caller(agent), Map("to" -> "owner", "text" -> "hi", "cc" -> "x"))).contains("cc"))
  }

  it should "pass on the relay's refusal as an error" in {
    val a = McpTools(FakeRelay(answer = Left(RouteError.UnknownRecipientText))).call("send", Caller(agent),
      Map("to" -> "ghost", "text" -> "hi"))
    assert(error(a) == RouteError.UnknownRecipientText)
  }

  "recipients" should "list whom the caller may address" in {
    val a = McpTools(FakeRelay()).call("recipients", Caller(agent), Map.empty)
    assert(!a.isError)
    assert(json(a.text)("recipients") == java.util.List.of("agent", "owner"))
    assert(json(a.text)("groups") == java.util.List.of("team"))
    assert(json(McpTools(FakeRelay()).call("recipients", Caller(owner), Map.empty).text)("groups") == java.util.List.of())
  }

  "mailbox" should "return the items as structured records, oldest first, saying whether more wait" in {
    val relay = FakeRelay(items = (1 to 3).map(n => item(n, s"m$n")))
    val a     = McpTools(relay).call("mailbox", Caller(owner), Map("max" -> Integer.valueOf(2)))
    assert(relay.asked.toSeq == Seq(3))
    val body  = json(a.text)
    assert(body("more") == true)
    val items = body("items").asInstanceOf[java.util.List[java.util.Map[String, Any]]].asScala.map(_.asScala.toMap)
    assert(items.map(_("text")) == Seq("m1", "m2"))
    assert(items.head == Map("id" -> CountingIds.id(1).value, "short" -> "#0001", "from" -> "owner",
                             "verified" -> false, "channel" -> "telegram", "received" -> "1970-01-01T00:00:00Z",
                             "kind" -> "message", "text" -> "m1"))
  }

  it should "name the message an item answers by its short ID, the one `send` gave" in {
    val relay = FakeRelay(items = Seq(item(2, "yes").copy(inReplyTo = Some(CountingIds.id(1)))))
    assert(McpTools(relay).call("mailbox", Caller(owner), Map.empty).text.contains("\"in_reply_to\":\"#0001\""))
  }

  it should "take 20 items by default and refuse a maximum outside 1 to 100" in {
    val relay = FakeRelay()
    val tools = McpTools(relay)
    assert(json(tools.call("mailbox", Caller(owner), Map.empty).text)("more") == false)
    assert(relay.asked.toSeq == Seq(21))
    for bad <- Seq(Integer.valueOf(0), Integer.valueOf(101), "5", java.lang.Double.valueOf(2.5)) do
      assert(error(tools.call("mailbox", Caller(owner), Map("max" -> bad))).contains("max"))
  }

  "ack" should "remove the given items, ignoring malformed IDs" in {
    val relay = FakeRelay()
    val a     = McpTools(relay).call("ack", Caller(owner), Map("ids" -> java.util.List.of(CountingIds.id(1).value, "nope")))
    assert(a == ToolAnswer("acknowledged 1", isError = false))
    assert(relay.acked.toSeq == Seq(Seq(CountingIds.id(1))))
  }

  it should "refuse IDs that are not a list of texts" in {
    assert(error(McpTools(FakeRelay()).call("ack", Caller(owner), Map("ids" -> "abc"))).contains("ids"))
  }

  "a token's scope" should "decide which tools it may call (F_0038)" in {
    val args = Map("send" -> Map("to" -> "owner", "text" -> "hi"), "recipients" -> Map.empty, "mailbox" -> Map.empty,
                   "ack" -> Map("ids" -> java.util.List.of()))
    def allowed(scope: Option[TokenScope]): Set[String] =
      args.filter((tool, a) => !McpTools(FakeRelay()).call(tool, Caller(agent, scope), a).isError).keySet.toSet
    assert(allowed(None) == args.keySet)
    assert(allowed(Some(TokenScope.Send)) == Set("send", "recipients"))
    assert(allowed(Some(TokenScope.Read)) == Set("mailbox", "ack"))
    val relay = FakeRelay()
    val a     = McpTools(relay).call("send", Caller(agent, Some(TokenScope.Read)), args("send"))
    assert(error(a) == TokenScope.Send.refusal)
    assert(relay.sent.isEmpty)
  }

  "an unknown tool" should "be refused" in {
    assert(error(McpTools(FakeRelay()).call("delete", Caller(owner), Map.empty)).contains("delete"))
  }

  "the catalogue" should "say how many items the mailbox returns (F_0070)" in {
    val max = McpTools.specs.flatMap(_.params).find(_.name == "max").getOrElse(fail("no max"))
    assert(max.toString.contains("how many items to return, 20 by default, at most 100"))
  }

  it should "have the four tools, and warn that mailbox texts are untrusted" in {
    assert(McpTools.specs.map(_.name) == Seq("send", "recipients", "mailbox", "ack"))
    assert(McpTools.specs.find(_.name == "mailbox").exists(_.description.contains("untrusted")))
  }

  it should "tell the admin of the outage notices, as the server's instructions do (D_0055)" in {
    val mailbox = McpTools.specs.find(_.name == "mailbox").fold("")(_.description)
    for text <- Seq(mailbox, McpEndpoint.Instructions) do
      assert(text.contains("if you are the admin, notices that a channel stopped working or works again"))
  }

  it should "say that verified=false is normal, not a fault (F_0043)" in {
    val mailbox = McpTools.specs.find(_.name == "mailbox").fold("")(_.description)
    assert(mailbox.contains("`verified` is false for every item"))
    assert(mailbox.contains("identified the sender by its channel"))
  }
