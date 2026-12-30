package it.grypho.scala.keryx
package app

import com.typesafe.config.{ConfigException, ConfigFactory, ConfigParseOptions, ConfigValueType}
import core.SecretStore

import java.nio.file.attribute.PosixFilePermission
import java.nio.file.{Files, Path}
import scala.jdk.CollectionConverters.*
import scala.util.Try

/** Secrets read from an owner-only HOCON file of `name = "value"` lines (DN13). The owner prefers
 *  a file to environment variables. Its `toString` shows only the number of secrets.
 *  @param values the secrets by name */
final class FileSecretStore private (values: Map[String, String]) extends SecretStore:

  def secret(name: String): Option[String] = values.get(name)

  override def toString: String = s"FileSecretStore(${values.size} secrets)"

/** Loads [[FileSecretStore]] values. */
object FileSecretStore:

  private val OwnerOnly = Set(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE,
                              PosixFilePermission.OWNER_EXECUTE)

  /** Loads a secrets file. Where the file system has POSIX permissions, a file that group or
   *  others may access is refused; on Windows there are none, and the check cannot run.
   *  @param file the file
   *  @return the secrets, or every error found; an error never quotes a secret */
  def load(file: Path): Either[List[String], FileSecretStore] =
    permissionErrors(file) match
      case Nil    => read(file)
      case errors => Left(errors)

  private def permissionErrors(file: Path): List[String] =
    Try(Files.getFileStore(file).supportsFileAttributeView("posix")).toEither match
      case Left(e)      => List(s"cannot read the secrets file $file: ${e.getMessage}")
      case Right(false) => Nil
      case Right(true)  =>
        val open = Files.getPosixFilePermissions(file).asScala.toSet -- OwnerOnly
        if open.isEmpty then Nil
        else List(s"the secrets file $file is open to others (${open.toList.map(_.toString).sorted.mkString(", ")}): make it owner-only, e.g. chmod 600")

  private def read(file: Path): Either[List[String], FileSecretStore] =
    Try(ConfigFactory.parseFile(file.toFile, ConfigParseOptions.defaults.setAllowMissing(false)).resolve()).toEither
      .left.map(e => List(s"cannot read the secrets file $file${mistake(e)}"))
      .flatMap { c =>
        val entries = c.entrySet.asScala.toList.map(e => e.getKey -> e.getValue).sortBy(_._1)
        val notText = entries.collect { case (k, v) if v.valueType != ConfigValueType.STRING => s"the secret '$k' is not text: quote it" }
        if notText.nonEmpty then Left(notText)
        else Right(FileSecretStore(entries.map((k, v) => k -> v.unwrapped.toString).toMap))
      }

  /** Why the file cannot be read. The parser's own message may quote a secret, so of a mistake in the
   *  text only the line is told: "near", because the parser can notice it one line later (F_0048). */
  private def mistake(e: Throwable): String = e match
    case io: ConfigException.IO => s": ${io.getMessage}"
    case _ =>
      val origin = e match
        case c: ConfigException => Option(c.origin)
        case _                  => None
      origin.map(_.lineNumber).filter(_ > 0).fold("")(n => s", near line $n") + ": write each secret as name = \"value\", in double quotes, " +
        "with \\\\ for a backslash and \\\" for a double quote"
