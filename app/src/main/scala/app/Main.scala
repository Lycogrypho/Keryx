package it.grypho.scala.keryx
package app

import core.SecretStore

import java.nio.file.{Files, Path}
import java.util.concurrent.CountDownLatch

/** The command line (DN13): `keryx [<file>]` runs the relay until the process is stopped;
 *  `keryx --check-config <file>` checks a configuration and its secrets and prints the users and
 *  the access matrix. */
object Main:

  /** The usage line. */
  val Usage: String = "usage: keryx [<configuration file>] | keryx --check-config <configuration file>"

  /** The configuration file read when none is named. */
  val DefaultFile: String = "keryx.conf"

  /** Runs the command line and exits with its code; serving returns only at shutdown.
   *  @param args the arguments */
  def main(args: Array[String]): Unit =
    val code = run(args.toSeq, Console.err.println, serve)
    if code != 0 then System.exit(code)

  /** The command line, testable.
   *  @param args  the arguments
   *  @param out   where messages go
   *  @param serve runs the relay on a checked configuration and returns the exit code
   *  @return the exit code: 0, 2 for a configuration or secrets error, 64 for a usage error */
  def run(args: Seq[String], out: String => Unit, serve: (KeryxConfig, SecretStore) => Int): Int =
    def checked(file: String)(next: (KeryxConfig, SecretStore) => Int): Int =
      load(Path.of(file)) match
        case Left(errors) =>
          errors.foreach(out)
          2
        case Right((config, secrets)) => next(config, secrets)
    args match
      case Seq("--check-config", file) =>
        checked(file) { (config, _) =>
          config.describe.foreach(out)
          out("configuration ok")
          0
        }
      case Seq(file) if !file.startsWith("-") => checked(file)(serve)
      case Seq()                              => checked(DefaultFile)(serve)
      case _ =>
        out(Usage)
        64

  /** Loads a configuration and its secrets, and checks that the TLS keystore opens. A configuration
   *  that needs no secret may have no secrets file.
   *  @param file the configuration file
   *  @return both, or every error found */
  def load(file: Path): Either[List[String], (KeryxConfig, SecretStore)] =
    ConfigLoader.load(file).flatMap { config =>
      val secrets: Either[List[String], SecretStore] =
        if config.requiredSecrets.isEmpty && !Files.exists(config.secretsFile) then Right(_ => None)
        else FileSecretStore.load(config.secretsFile)
      secrets.flatMap { s =>
        ConfigLoader.missingSecrets(config, s) match
          case Nil    => Keryx.openTls(config, s).left.map(List(_)).map(_ => (config, s))
          case errors => Left(errors)
      }
    }

  /** Runs the relay until the process is stopped, then stops it cleanly. */
  private def serve(config: KeryxConfig, secrets: SecretStore): Int =
    val keryx = Keryx.start(config, secrets)
    val done  = CountDownLatch(1)
    Runtime.getRuntime.addShutdownHook(Thread(() => { keryx.stop(); done.countDown() }))
    done.await()
    0
