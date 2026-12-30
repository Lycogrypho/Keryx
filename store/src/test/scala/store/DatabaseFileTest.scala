package it.grypho.scala.keryx
package store

import org.scalatest.flatspec.AnyFlatSpec

import java.net.URI
import java.nio.file.attribute.PosixFilePermissions
import java.nio.file.{FileSystems, Files, Path}
import scala.jdk.CollectionConverters.*

/** F_0053: the database's permissions (DN12). The rules are tested on the JDK's zip file system, which has
 *  POSIX permissions on every platform; SQLite's own files only where the system has them. */
class DatabaseFileTest extends AnyFlatSpec:

  /** Runs a test in the root of a new file system with POSIX permissions. */
  private def onPosix[A](f: Path => A): A =
    val dir = Files.createTempDirectory("keryx-posix")
    val zip = dir.resolve("fs.zip")
    try
      val fs = FileSystems.newFileSystem(URI.create(s"jar:${zip.toUri}"),
                                         Map("create" -> "true", "enablePosixFileAttributes" -> "true").asJava)
      try f(fs.getPath("/")) finally fs.close()
    finally
      Files.deleteIfExists(zip)
      Files.deleteIfExists(dir)

  private def permissions(file: Path): String = PosixFilePermissions.toString(Files.getPosixFilePermissions(file))

  "a new database" should "be created for its owner only" in onPosix { root =>
    val file = root.resolve("keryx.db")
    assert(DatabaseFile.prepare(file).isEmpty)
    assert(permissions(file) == "rw-------")
  }

  "an existing database" should "be reported when others may use it, and left as it is" in onPosix { root =>
    val file = Files.createFile(root.resolve("keryx.db"))
    Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-r--r--"))
    val warning = DatabaseFile.prepare(file)
    assert(warning.exists(w => w.contains("keryx.db") && w.contains("chmod 600")), warning)
    assert(permissions(file) == "rw-r--r--")
  }

  it should "pass without a word when only its owner may use it" in onPosix { root =>
    val file = Files.createFile(root.resolve("keryx.db"))
    Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-------"))
    assert(DatabaseFile.prepare(file).isEmpty)
  }

  "a database in a missing directory" should "be left to SQLite to report" in onPosix { root =>
    assert(DatabaseFile.prepare(root.resolve("missing").resolve("keryx.db")).isEmpty)
  }

  "SQLite's own files beside the database" should "be for its owner only too" in {
    val dir = Files.createTempDirectory("keryx-store")
    try
      assume(Files.getFileStore(dir).supportsFileAttributeView("posix"), "no POSIX permissions here")
      val store = SqliteMessageStore.open(dir.resolve("keryx.db"))
      try
        val files = Files.list(dir).iterator.asScala.toList
        assert(files.map(_.getFileName.toString).toSet == Set("keryx.db", "keryx.db-wal", "keryx.db-shm"))
        files.foreach(f => assert(permissions(f) == "rw-------", f))
      finally store.close()
    finally
      Files.list(dir).forEach(f => Files.deleteIfExists(f))
      Files.deleteIfExists(dir)
  }
