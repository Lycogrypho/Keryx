package it.grypho.scala.keryx
package store

import java.nio.charset.StandardCharsets.UTF_8
import java.sql.Connection
import scala.util.Using

/** Brings a database's schema up to date (DN12). Migrations are the resources
 *  `migrations/001.sql`, `002.sql` and so on, found by probing the next number, so no second list
 *  of them exists to fall out of step. Each runs in its own transaction with the version bump. */
private[store] object Migrations:

  private val Folder = "/it/grypho/scala/keryx/store/migrations"

  /** The SQL of a migration, if it exists.
   *  @param n its number
   *  @return its text */
  private def migration(n: Int): Option[String] =
    Option(getClass.getResourceAsStream(f"$Folder/$n%03d.sql")).map { in =>
      try String(in.readAllBytes(), UTF_8) finally in.close()
    }

  /** The schema version a database is at, 0 for a new one.
   *  @param conn the connection
   *  @return the version */
  def version(conn: Connection): Int =
    Using.resource(conn.createStatement()) { st =>
      st.executeUpdate("CREATE TABLE IF NOT EXISTS schema_version (version INTEGER NOT NULL)")
      Using.resource(st.executeQuery("SELECT MAX(version) FROM schema_version")) { rs =>
        if rs.next() then rs.getInt(1) else 0
      }
    }

  /** Applies every migration after the database's version, in order. A database of a newer Keryx is
   *  refused as it is: its rows may hold values this one cannot read (F_0050).
   *  @param conn a connection in auto-commit mode
   *  @return the version reached */
  def apply(conn: Connection): Int =
    val from  = version(conn)
    val known = Iterator.from(1).takeWhile(migration(_).isDefined).size
    if from > known then
      throw IllegalStateException(s"the database is at version $from, but this Keryx knows versions up to $known: " +
        "start the newer Keryx, or restore a copy of the database made before the update")
    Iterator.from(from + 1).map(n => n -> migration(n)).takeWhile(_._2.isDefined).foreach { (n, sql) =>
      conn.setAutoCommit(false)
      try
        Using.resource(conn.createStatement()) { st =>
          statements(sql.getOrElse("")).foreach(st.executeUpdate)
          st.executeUpdate(s"INSERT INTO schema_version (version) VALUES ($n)")
        }
        conn.commit()
      catch
        case e: Exception =>
          conn.rollback()
          throw IllegalStateException(s"database migration $n failed: ${e.getMessage}", e)
      finally conn.setAutoCommit(true)
    }
    version(conn)

  /** The statements of a migration: `--` comment lines dropped, split at `;`.
   *  @param sql the migration's text
   *  @return its statements */
  private def statements(sql: String): Seq[String] =
    sql.linesIterator.filterNot(_.trim.startsWith("--")).mkString("\n").split(';').map(_.trim).filter(_.nonEmpty).toSeq
