package it.grypho.scala.keryx
package store

import java.nio.file.attribute.PosixFilePermissions
import java.nio.file.{Files, Path}
import scala.jdk.CollectionConverters.*
import scala.util.Try

/** Keeps the database, which holds every message in clear, from the machine's other users (F_0053). Where
 *  the file system has no POSIX permissions, as on Windows, the folder's own access list decides. */
private[store] object DatabaseFile:

  private val OwnerOnly = PosixFilePermissions.fromString("rw-------")

  /** Creates a missing database file, empty, for its owner only: SQLite takes it as a new database, and gives
   *  its `-wal` and `-shm` files the same permissions. An existing file is left as it is.
   *  @param file the database file
   *  @return a warning, if others may use an existing file */
  def prepare(file: Path): Option[String] =
    if !hasPermissions(file) then None
    else if Files.notExists(file) then
      Files.createFile(file, PosixFilePermissions.asFileAttribute(OwnerOnly))
      None
    else
      val open = Files.getPosixFilePermissions(file).asScala.toSet
        .filterNot(p => p.name.startsWith("OWNER_")).toList.sortBy(_.ordinal)
      Option.when(open.nonEmpty)(s"the database $file is open to others (${open.mkString(", ")}): " +
        s"make it, and its -wal and -shm files, owner-only, e.g. chmod 600 $file*")

  /** Whether the file's folder is there and its file system has POSIX permissions. */
  private def hasPermissions(file: Path): Boolean =
    Try(Files.getFileStore(file.toAbsolutePath.getParent).supportsFileAttributeView("posix")).getOrElse(false)
