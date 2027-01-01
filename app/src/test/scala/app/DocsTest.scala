package it.grypho.scala.keryx
package app

import org.scalatest.flatspec.AnyFlatSpec

import java.nio.file.{Files, Path}
import scala.jdk.CollectionConverters.*
import scala.util.Using

/** D_0034: the public pages agree with the program. In a page, a `hocon` block is a whole configuration if it
 *  starts with `keryx {`, else what stands inside that section. */
class DocsTest extends AnyFlatSpec:

  private val root: Path =
    Iterator.iterate(Path.of(sys.props.getOrElse("user.dir", ".")).toAbsolutePath)(_.getParent).takeWhile(_ != null)
      .find(d => Files.isRegularFile(d.resolve("keryx.sample.conf"))).getOrElse(fail("the project's folder was not found"))

  private val reference = root.resolve("docs/configuration.md")

  private val pages: List[Path] =
    root.resolve("README.md") :: Using.resource(Files.walk(root.resolve("docs")))(_.iterator.asScala
      .filter(_.toString.endsWith(".md")).toList.sorted)

  /** What the pages write where a reader puts the hash of a token. */
  private val HashPlace = "SHA-256-OF-THE-TOKEN"

  private val Minimal =
    s"""access.default = ["*"], users.someone { channels = ["api"], token-sha256 = "${"0" * 64}" }"""

  private def load(text: String): Either[List[String], KeryxConfig] =
    // Each place gets a hash of its own, as two users cannot share a token.
    val parts  = text.split(HashPlace, -1).toList
    val filled = parts.head + parts.tail.zipWithIndex.map((part, i) => f"${i + 1}%064x$part").mkString
    ConfigLoader.parse(filled, root)

  private def inside(section: String): KeryxConfig =
    load(s"keryx {\n$Minimal\n$section\n}").fold(es => fail(s"$section: ${es.mkString("; ")}"), identity)

  "every configuration in the pages" should "be accepted" in {
    val blocks = for page <- pages; m <- "(?ms)^ *```hocon\\R(.*?)^ *```".r.findAllMatchIn(Files.readString(page))
                 yield (root.relativize(page), m.group(1))
    assert(blocks.size >= 8, "the pages lost their examples")
    for (page, text) <- blocks do
      if text.trim.startsWith("keryx {") then assert(load(text).isRight, s"$page: ${load(text)}") else inside(text)
  }

  "the configuration reference" should "list every key, and no other" in {
    val listed = "(?m)^\\| `([^`]+)` +\\|".r.findAllMatchIn(Files.readString(reference)).map(_.group(1)).toSet
    assert(ConfigLoader.keys -- listed == Set.empty, "missing from the page")
    assert(listed -- ConfigLoader.keys == Set.empty, "unknown to the program")
  }

  it should "state the real defaults" in {
    val defaults = "(?m)^\\| `([^`<]+)` +\\| `([^`]+)` +\\|".r.findAllMatchIn(Files.readString(reference))
      .map(m => (m.group(1), m.group(2))).toList
    assert(defaults.size >= 25, "the page lost its defaults")
    def compared(c: KeryxConfig) =
      (c.http, c.storePath, c.retention, c.secretsFile, c.engine, c.limits, c.telegram, c.xmpp.map(_.port))
    // What a default belongs to, where the section is optional.
    val needed = """telegram.bot-token-secret = "bot", xmpp { jid = "k@example.org", password-secret = "pw", host = "h" }"""
    val plain  = compared(inside(needed))
    for (key, value) <- defaults do assert(compared(inside(s"$needed\n$key = $value")) == plain, s"$key = $value")
  }

  "every link in the pages" should "lead to a file and a heading that exist" in {
    def anchors(page: Path): Set[String] =
      "(?m)^#+ (.+)$".r.findAllMatchIn(Files.readString(page))
        .map(_.group(1).trim.toLowerCase.replaceAll("[^a-z0-9 _-]", "").replace(' ', '-')).toSet
    for page <- pages; m <- "\\]\\(([^)\\s]+)\\)".r.findAllMatchIn(Files.readString(page)) do
      val link = m.group(1)
      if !link.matches("[a-z]+:.*") then
        val (path, anchor) = link.span(_ != '#')
        val target = if path.isEmpty then page else page.resolveSibling(path).normalize
        assert(Files.exists(target), s"${root.relativize(page)}: $link")
        if anchor.nonEmpty then assert(anchors(target)(anchor.drop(1)), s"${root.relativize(page)}: $link")
  }
