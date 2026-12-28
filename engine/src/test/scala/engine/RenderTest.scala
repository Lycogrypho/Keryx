package it.grypho.scala.keryx
package engine

import core.*
import org.scalatest.flatspec.AnyFlatSpec
import testkit.*

/** F_0024: a relayed message in the parts a channel takes. */
class RenderTest extends AnyFlatSpec:

  private def alias(s: String): UserAlias = UserAlias.parse(s).fold(e => fail(e), identity)

  private val limit = ChannelKind.Telegram.textLimit.getOrElse(fail("Telegram has a limit"))

  private def rendered(text: String, maxParts: Int = 6, kind: ChannelKind = ChannelKind.Telegram,
                       sender: String = "agent"): Rendered =
    Render.message(Envelope(CountingIds.id(1), alias(sender), ChannelKind.Mcp, alias("owner"), None,
                            MessageKind.Message, Body.text(text), None, Timestamp.ofEpochMilli(0),
                            Some(CountingIds.id(2))), kind, maxParts)

  /** The text of each part, without its header. */
  private def chunks(r: Rendered): Seq[String] =
    r.parts.zipWithIndex.map { (p, i) =>
      val header = s"#0001 agent (re #0002) (${i + 1}/${r.parts.size}): "
      assert(p.startsWith(header), p.take(60))
      p.stripPrefix(header)
    }

  "a message within the limit" should "be one part without a number" in {
    assert(rendered("hi") == Rendered(List("#0001 agent (re #0002): hi"), cut = false))
    val head = "#0001 agent (re #0002): ".length
    assert(rendered("x" * (limit - head)).parts.map(_.length) == List(limit))
  }

  "a longer message" should "be split into numbered parts within the limit, losing nothing" in {
    val text = "x" * 10_000
    val r    = rendered(text)
    assert(r.parts.size == 3)
    assert(!r.cut)
    assert(r.parts.forall(_.length <= limit))
    assert(chunks(r).mkString == text)
  }

  it should "break at a line end, else at a space, near the end of a part" in {
    val line  = "word " * 700 + "\n"
    val lines = chunks(rendered(line * 2))
    assert(lines == Seq(line, line))
    val words = "word " * 1600
    assert(chunks(rendered(words)).init.forall(_.endsWith("word ")))
    assert(chunks(rendered(words)).mkString == words)
  }

  it should "never break inside a surrogate pair" in {
    for shift <- 0 to 1 do
      val text  = "x" * shift + "😀" * 3000
      val parts = chunks(rendered(text))
      assert(parts.mkString == text)
      assert(parts.forall(p => !p.last.isHighSurrogate && !p.head.isLowSurrogate))
  }

  it should "be cut after the last part allowed, with an ellipsis" in {
    val r = rendered("x" * 20_000, maxParts = 2)
    assert(r.cut)
    assert(r.parts.size == 2)
    assert(r.parts.last.endsWith(Render.Ellipsis))
    assert(r.parts.forall(_.length <= limit))
  }

  it should "be one cut text without a number when only one part is allowed" in {
    val r = rendered("x" * 5000, maxParts = 1)
    assert(r.cut)
    assert(r.parts.map(_.length) == List(limit))
    assert(r.parts.head.startsWith("#0001 agent (re #0002): x"))
  }

  it should "fit whole in the default number of parts at the default size limit" in {
    val room = limit * 3 / 4
    val text = (("y" * room + "\n") * 6).take(LimitSettings().maxBodyBytes)
    assert(!rendered(text, EngineSettings().maxParts, sender = "a" * UserAlias.MaxLength).cut)
  }

  "a channel without a limit" should "get the message whole" in {
    assert(rendered("x" * 50_000, kind = ChannelKind.Mcp).parts.size == 1)
  }
