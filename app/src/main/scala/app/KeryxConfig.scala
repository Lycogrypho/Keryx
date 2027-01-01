package it.grypho.scala.keryx
package app

import core.*
import engine.{EngineSettings, LimitSettings}

import java.nio.file.Path
import scala.concurrent.duration.FiniteDuration

/** The server's keystore for HTTPS (DN11).
 *  @param keystore       the PKCS#12 file with the private key and its certificate
 *  @param passwordSecret the name of the secret holding its password */
final case class TlsSettings(keystore: Path, passwordSecret: String)

/** Where and how the HTTP server listens (DN11).
 *  @param host the interface to bind
 *  @param port the TCP port
 *  @param tls  the keystore for HTTPS; without it, plain HTTP
 *  @param docs whether the web API's documentation page is served, to anyone who can reach the port */
final case class HttpSettings(host: String, port: Int, tls: Option[TlsSettings] = None, docs: Boolean = false)

/** The Telegram channel's settings (DN14).
 *  @param botTokenSecret the name of the secret holding the bot's token
 *  @param allowBots      whether a configured user that is a bot is served (DN8) */
final case class TelegramSettings(botTokenSecret: String, allowBots: Boolean = false)

/** The XMPP channel's settings (DN14).
 *  @param address        Keryx's own XMPP address
 *  @param passwordSecret the name of the secret holding its password
 *  @param host           the server's host name, if it is not the one DNS gives for the address
 *  @param port           the server's port, used with `host` */
final case class XmppSettings(address: String, passwordSecret: String, host: Option[String] = None, port: Int = 5222)

/** Keryx's configuration, decoded and checked whole (DN13).
 *  @param directory   the users and groups
 *  @param access      who may write to whom
 *  @param tokens      each token's SHA-256, lower-case hex, with the user it authenticates and its scope
 *  @param http        the HTTP server's address and keystore
 *  @param storePath   the SQLite database file
 *  @param secretsFile the owner-only file of secrets
 *  @param telegram    the Telegram settings, if any user has a Telegram channel
 *  @param engine      the delivery engine's figures (DN7)
 *  @param limits      the abuse limits (DN8)
 *  @param xmpp        the XMPP settings, if any user has an XMPP channel
 *  @param admin       the user told when a channel stops working and when it works again, if any
 *  @param webhooks    each webhook's URL with the name of the secret its calls are signed with
 *  @param retention   how long messages are kept once they are finished with, counted from their arrival;
 *                     `None` for ever */
final case class KeryxConfig(directory: StaticDirectory, access: AccessPolicy, tokens: Map[String, Caller],
                             http: HttpSettings, storePath: Path, secretsFile: Path,
                             telegram: Option[TelegramSettings], engine: EngineSettings, limits: LimitSettings,
                             xmpp: Option[XmppSettings] = None, admin: Option[UserAlias] = None,
                             webhooks: Map[String, String] = Map.empty, retention: Option[FiniteDuration] = None):

  /** The names of the secrets the secrets file must hold. */
  def requiredSecrets: Seq[String] =
    telegram.map(_.botTokenSecret).toSeq ++ xmpp.map(_.passwordSecret) ++ http.tls.map(_.passwordSecret) ++
      webhooks.values.toSeq.sorted

  /** What `--check-config` prints of a valid configuration: the number of users, the groups with
   *  their members, then the effective access matrix. */
  def describe: Seq[String] =
    val n      = directory.users.size
    val groups = directory.groups.sortBy(_.name.value)
      .map(g => s"group ${g.name.value}: ${g.members.map(_.value).sorted.mkString(", ")}")
    (s"$n ${if n == 1 then "user" else "users"}" +: groups) ++ access.describe
