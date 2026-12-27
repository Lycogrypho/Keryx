package it.grypho.scala.keryx
package core

import org.scalatest.flatspec.AnyFlatSpec

/** F_0012: the chat-command parser every chat adapter shares (DN6). */
class ChatCommandTest extends AnyFlatSpec:

  import ChatCommand.*

  "/to" should "name a recipient and a text, keeping the text as written" in {
    assert(parse("/to owner hello there") == Send("owner", None, "hello there"))
    assert(parse("/to owner line one\n  line two") == Send("owner", None, "line one\n  line two"))
  }

  it should "take a channel after via, in any case" in {
    assert(parse("/to owner via MCP hi") == Send("owner", Some(ChannelKind.Mcp), "hi"))
  }

  it should "read via as text when no known channel follows it" in {
    assert(parse("/to owner via the back door") == Send("owner", None, "via the back door"))
  }

  it should "be refused without a recipient or without a text" in {
    assert(parse("/to").isInstanceOf[Invalid])
    assert(parse("/to owner").isInstanceOf[Invalid])
    assert(parse("/to owner via telegram").isInstanceOf[Invalid])
  }

  "a command" should "be read in any case, with a bot-name suffix dropped" in {
    assert(parse("/WHO") == Who)
    assert(parse("/to@KeryxBot owner hi") == Send("owner", None, "hi"))
    assert(parse("  /help  ") == Help)
  }

  it should "take Telegram's /start as /help" in {
    assert(parse("/start") == Help)
  }

  "an unknown command" should "be invalid, with the reason" in {
    assert(parse("/delete everything") == Invalid("unknown command /delete"))
  }

  "other text" should "be plain, for a native reply to use" in {
    assert(parse(" hello\nthere ") == Plain("hello\nthere"))
    assert(parse("") == Plain(""))
  }

  "the usage" should "show the three commands" in {
    Seq("/to", "/who", "/help").foreach(c => assert(Usage.contains(c)))
  }
