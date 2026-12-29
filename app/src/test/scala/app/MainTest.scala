package it.grypho.scala.keryx
package app

import org.scalatest.flatspec.AnyFlatSpec
import testkit.Keystores

import java.nio.file.{Files, Path}
import scala.collection.mutable

/** F_0036: the command line. */
class MainTest extends AnyFlatSpec:

  private val token = "b" * 64

  private val mcpOnly =
    s"""keryx {
       |  access.default = ["*"]
       |  users { agent { channels = ["mcp"], token-sha256 = "$token" }, owner { channels = ["mcp"], token-sha256 = "${"c" * 64}" } }
       |}""".stripMargin

  private val withTelegram =
    s"""keryx {
       |  telegram.bot-token-secret = "telegram-bot"
       |  access.default = ["*"]
       |  users { owner { channels = ["telegram:1001"] } }
       |}""".stripMargin

  /** Runs the command line on a configuration written to a temporary directory. */
  private def run(config: String, args: Path => Seq[String], secrets: Option[String] = None): (Int, Seq[String], Boolean) =
    val dir  = Files.createTempDirectory("keryx-main")
    val file = dir.resolve("keryx.conf")
    Files.writeString(file, config)
    secrets.foreach(s => Files.writeString(dir.resolve("secrets.conf"), s))
    val out    = mutable.Buffer.empty[String]
    var served = false
    val code   = Main.run(args(file), out += _, (_, _) => { served = true; 0 })
    (code, out.toSeq, served)

  "--check-config" should "print the users and the access matrix of a valid configuration" in {
    val (code, out, served) = run(mcpOnly, f => Seq("--check-config", f.toString))
    assert(code == 0)
    assert(out.contains("2 users"))
    assert(out.contains("agent -> agent, owner"))
    assert(!served)
  }

  it should "print every error of an invalid configuration, and exit with 2" in {
    val (code, out, _) = run("""keryx { colour = red, users {} }""", f => Seq("--check-config", f.toString))
    assert(code == 2)
    assert(out.exists(_.contains("colour")))
    assert(out.exists(_.contains("user")))
  }

  it should "report a required secret the secrets file lacks" in {
    val (code, out, _) = run(withTelegram, f => Seq("--check-config", f.toString), secrets = Some("other = \"x\""))
    assert(code == 2)
    assert(out.exists(_.contains("telegram-bot")))
  }

  it should "report a missing secrets file when a secret is required" in {
    val (code, out, _) = run(withTelegram, f => Seq("--check-config", f.toString))
    assert(code == 2)
    assert(out.exists(_.contains("secrets")))
  }

  it should "accept a configuration without secrets and without a secrets file" in {
    assert(run(mcpOnly, f => Seq("--check-config", f.toString))._1 == 0)
  }

  it should "open the TLS keystore, and report one it cannot open" in {
    val keystore = Keystores.selfSigned(Files.createTempDirectory("keryx-tls").resolve("keryx.p12"))
    val path     = keystore.toString.replace('\\', '/')
    val withTls  = mcpOnly.replace("access.default", s"""http.tls { keystore = "$path", password-secret = "tls" }
                                                        |  access.default""".stripMargin)
    def check(password: String) =
      run(withTls, f => Seq("--check-config", f.toString), secrets = Some(s"""tls = "$password""""))
    assert(check(Keystores.Password)._1 == 0)
    val (code, out, _) = check("wrong")
    assert(code == 2)
    assert(out.exists(_.contains("keryx.p12")), out)
  }

  "a configuration file alone" should "start the relay" in {
    val (code, _, served) = run(mcpOnly, f => Seq(f.toString))
    assert(code == 0)
    assert(served)
  }

  "an unknown option" should "print the usage and exit with 64" in {
    val (code, out, served) = run(mcpOnly, _ => Seq("--nope"))
    assert(code == 64)
    assert(out.exists(_.contains("--check-config")))
    assert(!served)
  }
