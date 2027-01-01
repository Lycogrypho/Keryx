package it.grypho.scala.keryx
package app

import com.typesafe.config.{Config, ConfigFactory, ConfigObject, ConfigParseOptions, ConfigUtil}
import core.*
import engine.{EngineSettings, LimitSettings}
import http.{HttpServer, WebhookAdapter, WebhookSecret}
import xmpp.XmppAddress

import java.nio.file.Path
import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*
import scala.util.Try

/** Reads and checks the configuration file (DN13). Every error is collected, so one run reports
 *  them all, and Keryx refuses to start on any: a half-configured relay is worse than none. */
object ConfigLoader:

  private type Checked[A] = Either[List[String], A]

  private val TopKeys      = Set("secrets-file", "store", "http", "telegram", "access", "engine", "limits", "users",
                                 "groups", "xmpp", "admin")
  private val UserKeys     = Set("channels", "token-sha256", "token-scope", "webhook-secret", "may-write",
                                 "intermediate-feedback", "public-key")
  private val EngineKeys   = Set("attempts-per-channel", "backoff", "max-backoff", "breaker-threshold", "breaker-open-for",
                                 "retry-interval", "retry-ttl", "mailbox-max-items", "mailbox-max-bytes", "workers",
                                 "queue-capacity", "tick", "max-parts", "notice-interval")
  private val LimitKeys    = Set("sender-per-minute", "pair-per-minute", "duplicate-window", "max-body-bytes",
                                 "ip-per-minute", "auth-failures", "auth-window", "lockout-for", "max-keys",
                                 "ignored-log-per-minute", "max-group-members")
  private val SectionKeys  = Map("store" -> Set("path", "retention"), "http" -> Set("host", "port", "tls", "allow-plaintext", "docs"),
                                 "http.tls" -> Set("keystore", "password-secret"),
                                 "telegram" -> Set("bot-token-secret", "allow-bots"),
                                 "xmpp" -> Set("jid", "password-secret", "host", "port"), "access" -> Set("default"),
                                 "engine" -> EngineKeys, "limits" -> LimitKeys)

  /** Every key the configuration may hold, for the check of its reference page. */
  private[app] def keys: Set[String] =
    val sections = SectionKeys.flatMap((section, names) => names.map(n => s"$section.$n")).toSet
    (TopKeys ++ sections ++ UserKeys.map(k => s"users.<name>.$k") + "groups.<name>") --
      SectionKeys.keySet - "users" - "groups"

  /** How long messages are kept by default (F_0040). */
  private val DefaultRetention = 90.days

  private val TokenShape   = "[0-9a-f]{64}".r
  private val TelegramChat = "-?[0-9]+".r

  /** A raw user, before the checks that span users.
   *  @param alias        the alias
   *  @param channels     the channels, in order of preference
   *  @param token        the token's SHA-256, if any
   *  @param scope        what the token is good for, if not for everything
   *  @param hookSecret   the name of the secret the user's webhook is signed with, if it has a webhook
   *  @param mayWrite     the user's own access list, if any
   *  @param intermediate the intermediate-feedback setting, if any
   *  @param publicKey    the public key, if any */
  private final case class RawUser(alias: UserAlias, channels: List[ChannelIdentity], token: Option[String],
                                   scope: Option[TokenScope], hookSecret: Option[String],
                                   mayWrite: Option[List[AccessEntry]], intermediate: Option[Boolean],
                                   publicKey: Option[String]):
    def toUser: User =
      User(alias, channels, publicKey, intermediate, readsMailbox = Caller(alias, scope).check(TokenScope.Read).isRight)

  /** Reads and checks a configuration file. Relative paths in it are resolved against its directory.
   *  @param file the file
   *  @return the configuration, or every error found */
  def load(file: Path): Either[List[String], KeryxConfig] =
    val absolute = file.toAbsolutePath
    Try(ConfigFactory.parseFile(absolute.toFile, ConfigParseOptions.defaults.setAllowMissing(false)).resolve())
      .toEither.left.map(e => List(s"cannot read $file: ${e.getMessage}"))
      .flatMap(decode(_, Option(absolute.getParent).getOrElse(absolute)))

  /** Reads and checks a configuration given as text.
   *  @param text the configuration
   *  @param base the directory relative paths are resolved against
   *  @return the configuration, or every error found */
  def parse(text: String, base: Path): Either[List[String], KeryxConfig] =
    Try(ConfigFactory.parseString(text).resolve())
      .toEither.left.map(e => List(s"cannot parse the configuration: ${e.getMessage}"))
      .flatMap(decode(_, base))

  /** The required secrets the secrets file lacks, or holds in a form that cannot be used, as errors.
   *  @param config  the configuration
   *  @param secrets the secrets
   *  @return one error per secret, never quoting it */
  def missingSecrets(config: KeryxConfig, secrets: SecretStore): List[String] =
    config.requiredSecrets.filter(secrets.secret(_).isEmpty).map(n => s"the secrets file has no '$n'").toList ++
      config.webhooks.values.toList.sorted.flatMap(n =>
        secrets.secret(n).flatMap(WebhookSecret.parse(_).left.toOption).map(e => s"the secret '$n' $e"))

  private def errorsOf(c: Checked[?]): List[String] = c.left.getOrElse(Nil)

  private def all[A](xs: List[Checked[A]]): Checked[List[A]] =
    val errors = xs.flatMap(errorsOf)
    if errors.nonEmpty then Left(errors) else Right(xs.collect { case Right(a) => a })

  private def read[A](c: Config, path: String, where: String)(get: (Config, String) => A): Checked[Option[A]] =
    if !c.hasPath(path) then Right(None)
    else Try(get(c, path)).toEither.left.map(e => List(s"$where.$path: ${e.getMessage}")).map(Some(_))

  private def unknownKeys(c: Config, allowed: Set[String], where: String): List[String] =
    c.root.keySet.asScala.toList.filterNot(allowed).sorted.map(k => s"$where: unknown key '$k'")

  private def decode(root: Config, base: Path): Checked[KeryxConfig] =
    Try(root.getConfig("keryx")).toEither.left.map(_ => List("the configuration has no 'keryx' section"))
      .flatMap(decodeKeryx(_, base))

  private def decodeKeryx(k: Config, base: Path): Checked[KeryxConfig] =
    val unknown = unknownKeys(k, TopKeys, "keryx") ++ SectionKeys.toList.sortBy(_._1).flatMap { (section, keys) =>
      Try(k.getConfig(section)).toOption.toList.flatMap(unknownKeys(_, keys, s"keryx.$section"))
    }
    val http        = httpSettings(k, base)
    val storePath   = read(k, "store.path", "keryx")(_.getString(_)).map(p => base.resolve(p.getOrElse("keryx.db")))
    val retention   = span(k, "store", "retention", DefaultRetention, mayBeZero = true).flatMap { t =>
      Either.cond(t == Duration.Zero || t >= 1.day, Option.when(t > Duration.Zero)(t),
                  List(s"keryx.store.retention must be at least 1 day, or 0 to keep every message, not $t"))
    }
    val secretsFile = read(k, "secrets-file", "keryx")(_.getString(_)).map(p => base.resolve(p.getOrElse("secrets.conf")))
    val telegram    = read(k, "telegram.bot-token-secret", "keryx")(_.getString(_)).flatMap {
      case Some(s) if s.trim.isEmpty => Left(List("keryx.telegram.bot-token-secret is empty"))
      case found                     => Right(found)
    }.flatMap { secret =>
      read(k, "telegram.allow-bots", "keryx")(_.getBoolean(_))
        .map(allow => secret.map(TelegramSettings(_, allow.getOrElse(false))))
    }
    val xmpp    = xmppSettings(k)
    val default = read(k, "access.default", "keryx")(_.getStringList(_).asScala.toList).flatMap {
      case None          => Left(List("keryx.access.default is missing: write [\"*\"] to let everyone write to everyone, or [] for nobody"))
      case Some(entries) => all(entries.map(e => AccessEntry.parse(e).left.map(m => List(s"keryx.access.default: $m"))))
    }
    val users  = rawUsers(k)
    val admin  = read(k, "admin", "keryx")(_.getString(_)).flatMap {
      case None       => Right(None)
      case Some(name) => UserAlias.parse(name).map(Some(_)).left.map(m => List(s"keryx.admin: $m"))
    }
    val strayAdmin = for us <- users; a <- admin
      yield a.filterNot(us.map(_.alias).contains).map(n => s"keryx.admin names an unknown user '${n.value}'").toList
    val groups = rawGroups(k)
    val engine = engineSettings(k)
    val limits = limitSettings(k)
    val joined = for us <- users; gs <- groups; d <- default; tg <- telegram; x <- xmpp; l <- limits
      yield crossCheck(us, gs, d, tg, x, l.maxGroupMembers)
    val errors = unknown ++
      List(http, storePath, retention, secretsFile, telegram, xmpp, default, users, admin, groups, engine, limits).flatMap(errorsOf) ++
      strayAdmin.getOrElse(Nil) ++
      joined.toOption.toList.flatMap(errorsOf)
    if errors.nonEmpty then Left(errors)
    else
      for
        (directory, access, tokens, webhooks) <- joined.flatten
        h <- http; sp <- storePath; sf <- secretsFile; tg <- telegram; x <- xmpp; e <- engine; l <- limits; a <- admin
        r <- retention
      yield KeryxConfig(directory, access, tokens, h, sp, sf, tg, e, l, x, a, webhooks, r)

  /** An optional count in a section: at least 1. */
  private def count(k: Config, section: String, key: String, default: Int): Checked[Int] =
    read(k, s"$section.$key", "keryx")(_.getInt(_)).flatMap { v =>
      val n = v.getOrElse(default)
      Either.cond(n >= 1, n, List(s"keryx.$section.$key must be at least 1, not $n"))
    }

  /** An optional size in bytes in a section, in HOCON's units (`10M`): at least 1. */
  private def size(k: Config, section: String, key: String, default: Long): Checked[Long] =
    read(k, s"$section.$key", "keryx")(_.getBytes(_).longValue).flatMap { v =>
      val n = v.getOrElse(default)
      Either.cond(n >= 1, n, List(s"keryx.$section.$key must be at least 1 byte, not $n"))
    }

  /** An optional duration in a section, in HOCON's units (`5m`): more than zero, or zero when allowed. */
  private def span(k: Config, section: String, key: String, default: FiniteDuration,
                   mayBeZero: Boolean = false): Checked[FiniteDuration] =
    read(k, s"$section.$key", "keryx")((c, p) => c.getDuration(p).toMillis.millis).flatMap { v =>
      val t = v.getOrElse(default)
      Either.cond(t > Duration.Zero || (mayBeZero && t == Duration.Zero), t,
                  List(s"keryx.$section.$key must be ${if mayBeZero then "zero or more" else "more than zero"}, not $t"))
    }

  /** The `limits` section: each key optional, with [[LimitSettings]]'s default. */
  private def limitSettings(k: Config): Checked[LimitSettings] =
    val d = LimitSettings()
    val sender    = count(k, "limits", "sender-per-minute", d.senderPerMinute)
    val pair      = count(k, "limits", "pair-per-minute", d.pairPerMinute)
    val window    = span(k, "limits", "duplicate-window", d.duplicateWindow, mayBeZero = true)
    val body      = size(k, "limits", "max-body-bytes", d.maxBodyBytes.toLong).flatMap { n =>
      Either.cond(n <= Keryx.LargestBody, n.toInt,
                  List(s"keryx.limits.max-body-bytes is too large: at most ${Keryx.LargestBody}, not $n"))
    }
    val ip        = count(k, "limits", "ip-per-minute", d.ipPerMinute)
    val failures  = count(k, "limits", "auth-failures", d.authFailures)
    val authSpan  = span(k, "limits", "auth-window", d.authWindow)
    val lockout   = span(k, "limits", "lockout-for", d.lockoutFor)
    val keys      = count(k, "limits", "max-keys", d.maxKeys)
    val ignored   = count(k, "limits", "ignored-log-per-minute", d.ignoredLogPerMinute)
    val members   = count(k, "limits", "max-group-members", d.maxGroupMembers)
    val errors = List(sender, pair, window, body, ip, failures, authSpan, lockout, keys, ignored, members).flatMap(errorsOf)
    if errors.nonEmpty then Left(errors)
    else
      for
        s <- sender; p <- pair; w <- window; b <- body; i <- ip; f <- failures; aw <- authSpan; l <- lockout
        mk <- keys; ig <- ignored; mg <- members
      yield LimitSettings(s, p, w, b, i, f, aw, l, mk, ig, mg)

  /** The `engine` section: each key optional, with [[EngineSettings]]'s default. */
  private def engineSettings(k: Config): Checked[EngineSettings] =
    val d = EngineSettings()
    val attempts      = count(k, "engine", "attempts-per-channel", d.attemptsPerChannel)
    val backoff       = span(k, "engine", "backoff", d.backoff)
    val maxBackoff    = span(k, "engine", "max-backoff", d.maxBackoff)
    val threshold     = count(k, "engine", "breaker-threshold", d.breakerThreshold)
    val openFor       = span(k, "engine", "breaker-open-for", d.breakerOpenFor)
    val retryInterval = span(k, "engine", "retry-interval", d.retryInterval)
    val retryTtl      = span(k, "engine", "retry-ttl", d.retryTtl, mayBeZero = true)
    val maxItems      = count(k, "engine", "mailbox-max-items", d.mailboxMaxItems)
    val maxBytes      = size(k, "engine", "mailbox-max-bytes", d.mailboxMaxBytes)
    val workers       = count(k, "engine", "workers", d.workers)
    val capacity      = count(k, "engine", "queue-capacity", d.queueCapacity)
    val tick          = span(k, "engine", "tick", d.tick)
    val maxParts      = count(k, "engine", "max-parts", d.maxParts)
    val notice        = span(k, "engine", "notice-interval", d.noticeInterval)
    val order = for b <- backoff; m <- maxBackoff yield
      Either.cond(b <= m, (), List(s"keryx.engine.backoff ($b) must not exceed keryx.engine.max-backoff ($m)"))
    val errors = List(attempts, backoff, maxBackoff, threshold, openFor, retryInterval, retryTtl, maxItems, maxBytes,
                      workers, capacity, tick, maxParts, notice).flatMap(errorsOf) ++ order.toOption.toList.flatMap(errorsOf)
    if errors.nonEmpty then Left(errors)
    else
      for
        a <- attempts; b <- backoff; m <- maxBackoff; th <- threshold; o <- openFor; ri <- retryInterval
        rt <- retryTtl; mi <- maxItems; mb <- maxBytes; w <- workers; c <- capacity; t <- tick
        p <- maxParts; n <- notice
      yield EngineSettings(a, b, m, th, o, ri, rt, mi, mb, w, c, t, p, n)

  /** The `http` section. Plain HTTP that other machines can reach is refused unless allowed in so many
   *  words: the tokens would cross the network in clear (DN11). */
  private def httpSettings(k: Config, base: Path): Checked[HttpSettings] =
    for
      named <- read(k, "http.host", "keryx")(_.getString(_))
      host   = named.getOrElse("127.0.0.1")
      port  <- read(k, "http.port", "keryx")(_.getInt(_))
      p      = port.getOrElse(8080)
      _     <- Either.cond(p >= 1 && p <= 65535, (), List(s"keryx.http.port must be between 1 and 65535, not $p"))
      tls   <- tlsSettings(k, base)
      plain <- read(k, "http.allow-plaintext", "keryx")(_.getBoolean(_))
      _     <- Either.cond(tls.isDefined || plain.contains(true) || HttpServer.isLoopback(host), (),
                 List(s"keryx.http.host '$host' can be reached from other machines, and tokens would cross the network in " +
                   "clear: set keryx.http.tls, or keryx.http.allow-plaintext = true if the network is trusted"))
      docs  <- read(k, "http.docs", "keryx")(_.getBoolean(_))
    yield HttpSettings(host, p, tls, docs.getOrElse(false))

  private def tlsSettings(k: Config, base: Path): Checked[Option[TlsSettings]] =
    if !k.hasPath("http.tls") then Right(None)
    else
      for
        keystore <- read(k, "http.tls.keystore", "keryx")(_.getString(_))
        secret   <- read(k, "http.tls.password-secret", "keryx")(_.getString(_))
        both     <- keystore.zip(secret).filter((f, s) => f.trim.nonEmpty && s.trim.nonEmpty)
                      .toRight(List("keryx.http.tls needs keystore and password-secret"))
      yield Some(TlsSettings(base.resolve(both._1), both._2))

  private def xmppSettings(k: Config): Checked[Option[XmppSettings]] =
    if !k.hasPath("xmpp") then Right(None)
    else
      for
        jid     <- read(k, "xmpp.jid", "keryx")(_.getString(_))
        secret  <- read(k, "xmpp.password-secret", "keryx")(_.getString(_))
        both    <- jid.zip(secret).filter((_, s) => s.trim.nonEmpty)
                     .toRight(List("keryx.xmpp needs jid and password-secret"))
        address <- XmppAddress.parse(both._1).left.map(m => List(s"keryx.xmpp.jid: $m"))
        host    <- read(k, "xmpp.host", "keryx")(_.getString(_))
        port    <- read(k, "xmpp.port", "keryx")(_.getInt(_))
        p        = port.getOrElse(5222)
        _       <- Either.cond(p >= 1 && p <= 65535, (), List(s"keryx.xmpp.port must be between 1 and 65535, not $p"))
        _       <- Either.cond(port.isEmpty || host.isDefined, (), List("keryx.xmpp.port needs keryx.xmpp.host"))
      yield Some(XmppSettings(address, both._2, host, p))

  private def rawUsers(k: Config): Checked[List[RawUser]] =
    Try(k.getObject("users")).toOption match
      case None                      => Left(List("keryx.users lists no user"))
      case Some(users) if users.isEmpty => Left(List("keryx.users lists no user"))
      case Some(users) =>
        all(users.keySet.asScala.toList.sorted.map { name =>
          users.get(name) match
            case o: ConfigObject => rawUser(name, o.toConfig)
            case _               => Left(List(s"user '$name' is not an object"))
        })

  private def rawUser(name: String, c: Config): Checked[RawUser] =
    val where   = s"user '$name'"
    val alias   = UserAlias.parse(name).left.map(m => List(s"$where: $m"))
    val address = alias.fold(_ => name, _.value)
    val channels = read(c, "channels", where)(_.getStringList(_).asScala.toList).flatMap {
      case None | Some(Nil) => Left(List(s"$where has no channel"))
      case Some(specs)      => all(specs.map(channel(_, address, where)))
    }
    val token = read(c, "token-sha256", where)(_.getString(_)).flatMap {
      case Some(t) if !TokenShape.matches(t) => Left(List(s"$where: token-sha256 must be 64 lower-case hex characters"))
      case found                             => Right(found)
    }
    val scope = read(c, "token-scope", where)(_.getString(_)).flatMap {
      case None                          => Right(None)
      case Some(_) if !c.hasPath("token-sha256") => Left(List(s"$where: token-scope needs token-sha256"))
      case Some(name) =>
        TokenScope.parse(name).map(Some(_))
          .toRight(List(s"$where: unknown token-scope '$name'; known: ${TokenScope.values.map(_.name).mkString(", ")}"))
    }
    val hookSecret = read(c, "webhook-secret", where)(_.getString(_)).flatMap { secret =>
      val hooks = channels.toOption.fold(0)(_.count(_.kind == ChannelKind.Webhook))
      if channels.isLeft then Right(secret)
      else if hooks > 1 then Left(List(s"$where has $hooks webhook channels: only one is allowed"))
      else if hooks == 1 && secret.forall(_.trim.isEmpty) then
        Left(List(s"$where: a webhook channel needs webhook-secret, the name of a secret"))
      else if hooks == 0 && secret.isDefined then Left(List(s"$where: webhook-secret needs a webhook channel"))
      else Right(secret)
    }
    val mayWrite = read(c, "may-write", where)(_.getStringList(_).asScala.toList).flatMap {
      case None          => Right(None)
      case Some(entries) => all(entries.map(e => AccessEntry.parse(e).left.map(m => List(s"$where: may-write: $m")))).map(Some(_))
    }
    val intermediate = read(c, "intermediate-feedback", where)(_.getBoolean(_))
    val publicKey    = read(c, "public-key", where)(_.getString(_))
    val missingToken = channels.toOption.flatMap(_.find(_.kind.mode == ChannelMode.Pull))
      .filter(_ => token.toOption.flatten.isEmpty && token.isRight)
      .map(c => s"$where: an ${c.kind.name} channel needs token-sha256").toList
    val errors = unknownKeys(c, UserKeys, where) ++ missingToken ++
      List(alias, channels, token, scope, hookSecret, mayWrite, intermediate, publicKey).flatMap(errorsOf)
    if errors.nonEmpty then Left(errors)
    else
      for
        a <- alias; cs <- channels; t <- token; s <- scope; hs <- hookSecret; mw <- mayWrite; i <- intermediate
        pk <- publicKey
      yield RawUser(a, cs, t, s, hs, mw, i, pk)

  /** The optional `groups` section: each name with the list of its members' aliases. */
  private def rawGroups(k: Config): Checked[List[Group]] =
    if !k.hasPath("groups") then Right(Nil)
    else
      Try(k.getObject("groups")).toEither.left.map(e => List(s"keryx.groups: ${e.getMessage}"))
        .flatMap(groups => all(groups.keySet.asScala.toList.sorted.map(rawGroup(_, groups.toConfig))))

  private def rawGroup(name: String, groups: Config): Checked[Group] =
    val where = s"group '$name'"
    val alias = UserAlias.parse(name).left.map(m => List(s"$where: $m"))
    val members = Try(groups.getStringList(ConfigUtil.quoteString(name)).asScala.toList).toEither
      .left.map(e => List(s"$where: ${e.getMessage}"))
      .flatMap {
        case Nil   => Left(List(s"$where has no member"))
        case names => all(names.map(n => UserAlias.parse(n).left.map(m => List(s"$where: $m"))))
      }
    val errors = List(alias, members).flatMap(errorsOf)
    if errors.nonEmpty then Left(errors)
    else for a <- alias; ms <- members yield Group(a, ms.distinct)

  private def channel(spec: String, alias: String, where: String): Checked[ChannelIdentity] =
    val (kindText, address) = spec.split(":", 2) match
      case Array(k, a) => (k, Some(a))
      case parts       => (parts.headOption.getOrElse(""), None)
    (ChannelKind.parse(kindText), address) match
      case (None, _) =>
        Left(List(s"$where: unknown channel '$kindText' in '$spec'; known: ${ChannelKind.values.map(_.name).mkString(", ")}"))
      case (Some(k @ (ChannelKind.Mcp | ChannelKind.Api)), None) => Right(ChannelIdentity(k, alias))
      case (Some(k @ (ChannelKind.Mcp | ChannelKind.Api)), Some(_)) =>
        Left(List(s"$where: an ${k.name} channel takes no address, write '${k.name}'"))
      case (Some(ChannelKind.Xmpp), a) =>
        XmppAddress.parse(a.getOrElse("")).map(ChannelIdentity(ChannelKind.Xmpp, _))
          .left.map(m => List(s"$where: an xmpp channel needs an address, as 'xmpp:alice@example.org': $m"))
      case (Some(ChannelKind.Webhook), a) =>
        WebhookAdapter.parseUrl(a.getOrElse("")).map(ChannelIdentity(ChannelKind.Webhook, _))
          .left.map(m => List(s"$where: a webhook channel needs a URL, as 'webhook:https://example.org/keryx': $m"))
      case (Some(ChannelKind.Telegram), Some(a)) if TelegramChat.matches(a) => Right(ChannelIdentity(ChannelKind.Telegram, a))
      case (Some(ChannelKind.Telegram), _) =>
        Left(List(s"$where: a telegram channel needs the numeric chat ID, as 'telegram:123456789'"))

  private def crossCheck(users: List[RawUser], groups: List[Group], default: List[AccessEntry],
                         telegram: Option[TelegramSettings], xmpp: Option[XmppSettings], maxMembers: Int)
      : Checked[(StaticDirectory, AccessPolicy, Map[String, Caller], Map[String, String])] =
    def owners(as: List[UserAlias]): String = as.map(_.value).sorted.mkString(", ")
    val known = users.map(_.alias).toSet
    val sharedNames = (users.map(_.alias) ++ groups.map(_.name)).groupBy(identity).toList
      .collect { case (a, as) if as.size > 1 => s"the name '${a.value}' is used more than once, by users or groups" }.sorted
    val badGroups = groups.flatMap { g =>
      g.members.filterNot(known).map(m => s"group '${g.name.value}' names an unknown user '${m.value}'") ++
        Option.when(g.members.size > maxMembers)(
          s"group '${g.name.value}' has ${g.members.size} members, more than keryx.limits.max-group-members ($maxMembers)")
    }
    val sharedIdentities = users.flatMap(u => u.channels.map(_ -> u.alias)).groupMap(_._1)(_._2).toList
      .collect { case (id, as) if as.size > 1 =>
        // A webhook's URL may hold a key of its own.
        val name = if id.kind == ChannelKind.Webhook then "webhook" else s"${id.kind.name}:${id.address}"
        s"the identity '$name' belongs to several users: ${owners(as)}" }.sorted
    val sharedTokens = users.flatMap(u => u.token.map(_ -> u.alias)).groupMap(_._1)(_._2).toList
      .collect { case (_, as) if as.size > 1 => s"the same token-sha256 is given to several users: ${owners(as)}" }.sorted
    // With a shared secret, the program behind one webhook could forge calls to the other.
    val sharedSecrets = users.flatMap(u => u.hookSecret.map(_ -> u.alias)).groupMap(_._1)(_._2).toList
      .collect { case (_, as) if as.size > 1 => s"the same webhook-secret is given to several users: ${owners(as)}" }.sorted
    val webhooks =
      for u <- users; s <- u.hookSecret.toList; c <- u.channels if c.kind == ChannelKind.Webhook yield c.address -> s
    val noTelegram = Option.when(telegram.isEmpty && users.exists(_.channels.exists(_.kind == ChannelKind.Telegram)))(
      "users have telegram channels but there is no keryx.telegram section with bot-token-secret").toList
    val noXmpp = Option.when(xmpp.isEmpty && users.exists(_.channels.exists(_.kind == ChannelKind.Xmpp)))(
      "users have xmpp channels but there is no keryx.xmpp section with jid and password-secret").toList
    val access = AccessPolicy.build(users.map(_.alias), users.flatMap(u => u.mayWrite.map(u.alias -> _)).toMap, default,
                                    groups)
    val errors = sharedNames ++ badGroups ++ sharedIdentities ++ sharedTokens ++ sharedSecrets ++ noTelegram ++ noXmpp ++ errorsOf(access)
    if errors.nonEmpty then Left(errors)
    else
      access.map(a => (StaticDirectory(users.map(_.toUser), groups), a,
                       users.flatMap(u => u.token.map(_ -> Caller(u.alias, u.scope))).toMap, webhooks.toMap))
