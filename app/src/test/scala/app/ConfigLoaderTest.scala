package it.grypho.scala.keryx
package app

import core.*
import engine.{EngineSettings, LimitSettings}
import org.scalatest.flatspec.AnyFlatSpec

import java.nio.file.attribute.PosixFilePermissions
import java.nio.file.{Files, Path}
import scala.concurrent.duration.*

/** F_0005: the configuration file, its checks, and the secrets file (DN13). */
class ConfigLoaderTest extends AnyFlatSpec:

  private val base = Path.of("conf-dir").toAbsolutePath

  private val ownerToken = "a" * 64
  private val agentToken = "b" * 64

  private val valid =
    s"""keryx {
       |  telegram { bot-token-secret = "telegram-bot" }
       |  access.default = ["*"]
       |  users {
       |    owner { channels = ["telegram:1001", "mcp"], token-sha256 = "$ownerToken" }
       |    agent {
       |      channels = ["mcp"]
       |      token-sha256 = "$agentToken"
       |      may-write = ["owner"]
       |      intermediate-feedback = false
       |    }
       |  }
       |}""".stripMargin

  private def loaded(text: String): KeryxConfig =
    ConfigLoader.parse(text, base).fold(es => fail(es.mkString("\n")), identity)

  private def errors(text: String): List[String] =
    ConfigLoader.parse(text, base).left.getOrElse(fail("the configuration was accepted"))

  private def alias(s: String): UserAlias = UserAlias.parse(s).fold(e => fail(e), identity)

  private def withUser(user: String): String =
    s"""keryx { access.default = ["*"], users { $user } }"""

  "a valid configuration" should "decode users with their channels in order" in {
    val c = loaded(valid)
    assert(c.directory.user(alias("owner")).map(_.channels).contains(List(
      ChannelIdentity(ChannelKind.Telegram, "1001"), ChannelIdentity(ChannelKind.Mcp, "owner"))))
    assert(c.directory.user(alias("agent")).flatMap(_.intermediateFeedback).contains(false))
  }

  it should "decode the access lists" in {
    val c = loaded(valid)
    assert(c.access.describe == Seq("agent -> owner", "owner -> agent, owner"))
  }

  it should "map token hashes to users" in {
    val c = loaded(valid)
    assert(c.tokens == Map(ownerToken -> Caller(alias("owner")), agentToken -> Caller(alias("agent"))))
  }

  it should "take defaults for HTTP, the store and the secrets file, relative to the file's directory" in {
    val c = loaded(valid)
    assert(c.http == HttpSettings("127.0.0.1", 8080))
    assert(c.storePath == base.resolve("keryx.db"))
    assert(c.secretsFile == base.resolve("secrets.conf"))
  }

  it should "require the Telegram bot token as a secret" in {
    val c = loaded(valid)
    assert(c.telegram.map(_.botTokenSecret).contains("telegram-bot"))
    assert(c.requiredSecrets == Seq("telegram-bot"))
  }

  it should "describe itself with its users and the access matrix" in {
    assert(loaded(valid).describe == Seq("2 users", "agent -> owner", "owner -> agent, owner"))
  }

  it should "ignore Telegram bots unless allowed" in {
    assert(loaded(valid).telegram.exists(!_.allowBots))
    val allowing = loaded(valid.replace("bot-token-secret = \"telegram-bot\"",
                                        "bot-token-secret = \"telegram-bot\", allow-bots = true"))
    assert(allowing.telegram.exists(_.allowBots))
  }

  it should "take the engine's defaults when it has no engine section" in {
    assert(loaded(valid).engine == EngineSettings())
  }

  "the admin" should "be a configured user, and none when left out" in {
    assert(loaded(valid).admin.isEmpty)
    def withAdmin(name: String): String = valid.replace("access.default", s"admin = \"$name\"\n  access.default")
    assert(loaded(withAdmin("owner")).admin.contains(alias("owner")))
    assert(errors(withAdmin("nobody")) == List("keryx.admin names an unknown user 'nobody'"))
    assert(errors(withAdmin("not a name")).exists(_.startsWith("keryx.admin: ")))
  }

  private def withHttp(http: String): String = valid.replace("access.default", s"http { $http }\n  access.default")

  "the http section" should "name a keystore and the secret holding its password" in {
    val c = loaded(withHttp("""host = "0.0.0.0", tls { keystore = "keryx.p12", password-secret = "keystore" }"""))
    assert(c.http == HttpSettings("0.0.0.0", 8080, Some(TlsSettings(base.resolve("keryx.p12"), "keystore"))))
    assert(c.requiredSecrets == Seq("telegram-bot", "keystore"))
  }

  it should "refuse a host other machines can reach without TLS, naming both remedies" in {
    val es = errors(withHttp("""host = "0.0.0.0""""))
    assert(es.exists(e => e.contains("0.0.0.0") && e.contains("http.tls") && e.contains("http.allow-plaintext")), es)
    assert(loaded(withHttp("""host = "0.0.0.0", allow-plaintext = true""")).http == HttpSettings("0.0.0.0", 8080))
    assert(loaded(withHttp("host = localhost")).http == HttpSettings("localhost", 8080))
  }

  it should "serve the API's documentation only when asked to" in {
    assert(!loaded(valid).http.docs)
    assert(loaded(withHttp("docs = true")).http == HttpSettings("127.0.0.1", 8080, docs = true))
  }

  it should "refuse a tls section without its two keys, or with an unknown one" in {
    val es = errors(withHttp("""tls { keystore = "keryx.p12", password = "secret" }"""))
    assert(es.exists(_.contains("keryx.http.tls needs keystore and password-secret")), es)
    assert(es.exists(_.contains("keryx.http.tls: unknown key 'password'")), es)
  }

  "the engine section" should "set the engine's figures, durations and sizes in HOCON's units" in {
    val c = loaded(valid.replace("access.default",
      "engine { attempts-per-channel = 2, max-backoff = 20s, retry-ttl = 0, mailbox-max-bytes = 1M, workers = 4, max-parts = 2, notice-interval = 1h }\n  access.default"))
    assert(c.engine == EngineSettings(attemptsPerChannel = 2, maxBackoff = 20.seconds, retryTtl = Duration.Zero,
                                      mailboxMaxBytes = 1024L * 1024, workers = 4, maxParts = 2, noticeInterval = 1.hour))
  }

  it should "refuse an unknown key, a figure below one, and a backoff above its maximum" in {
    val es = errors(valid.replace("access.default",
      "engine { retries = 2, workers = 0, backoff = 1m, max-backoff = 10s, tick = 0s }\n  access.default"))
    assert(es.exists(_.contains("retries")), es)
    assert(es.exists(_.contains("workers")), es)
    assert(es.exists(_.contains("backoff")), es)
    assert(es.exists(_.contains("tick")), es)
  }

  "the limits section" should "default every limit" in {
    assert(loaded(valid).limits == LimitSettings())
  }

  it should "set the limits, a zero duplicate window turning the filter off" in {
    val c = loaded(valid.replace("access.default",
      "limits { sender-per-minute = 5, duplicate-window = 0, max-body-bytes = 4K, lockout-for = 1h }\n  access.default"))
    assert(c.limits == LimitSettings(senderPerMinute = 5, duplicateWindow = Duration.Zero, maxBodyBytes = 4096,
                                     lockoutFor = 1.hour))
  }

  it should "refuse an unknown key and a limit below one" in {
    val es = errors(valid.replace("access.default", "limits { per-minute = 5, pair-per-minute = 0 }\n  access.default"))
    assert(es.exists(_.contains("per-minute")), es)
    assert(es.exists(_.contains("pair-per-minute")), es)
  }

  "loading" should "report every error at once" in {
    val es = errors("""keryx { colour = red, users { "Bad Alias" { channels = ["fax:1"] } } }""")
    assert(es.exists(_.contains("colour")), es)
    assert(es.exists(_.contains("Bad Alias")), es)
    assert(es.exists(_.contains("access.default")), es)
  }

  it should "refuse an unknown key in a user, such as a typo of may-write" in {
    assert(errors(withUser("""agent { channels = ["mcp"], token-sha256 = """" + agentToken + """", may_write = ["*"] }"""))
      .exists(_.contains("may_write")))
  }

  it should "refuse an unknown channel kind" in {
    assert(errors(withUser("""owner { channels = ["fax:1"] }""")).exists(_.contains("fax")))
  }

  it should "refuse a Telegram channel without a numeric address" in {
    assert(errors(withUser("""owner { channels = ["telegram"] }""")).nonEmpty)
    assert(errors(withUser("""owner { channels = ["telegram:@owner"] }""")).exists(_.contains("numeric")))
  }

  it should "refuse an MCP channel with an address" in {
    assert(errors(withUser("""agent { channels = ["mcp:other"], token-sha256 = """" + agentToken + """" }""")).nonEmpty)
  }

  it should "refuse a user without channels" in {
    assert(errors(withUser("""agent { channels = [] }""")).exists(_.contains("channel")))
  }

  it should "refuse an MCP user without a token, and a malformed token" in {
    assert(errors(withUser("""agent { channels = ["mcp"] }""")).exists(_.contains("token-sha256")))
    assert(errors(withUser("""agent { channels = ["mcp"], token-sha256 = "ABC" }""")).exists(_.contains("token-sha256")))
  }

  it should "refuse a token or an identity used by two users" in {
    val twice = errors(withUser(
      s"""a { channels = ["mcp", "telegram:7"], token-sha256 = "$agentToken" }
         |b { channels = ["mcp", "telegram:7"], token-sha256 = "$agentToken" }""".stripMargin))
    assert(twice.exists(_.contains("token")), twice)
    assert(twice.exists(_.contains("telegram:7")), twice)
  }

  private def withGroups(groups: String): String = valid.replace("access.default", s"groups { $groups }\n  access.default")

  "the groups section" should "define groups, which an access list may name" in {
    val c = loaded(withGroups("""Team = ["owner", "agent", "Owner"]""").replace("""may-write = ["owner"]""",
                                                                                """may-write = ["team"]"""))
    assert(c.directory.group(alias("team")).contains(Group(alias("team"), Seq(alias("owner"), alias("agent")))))
    assert(c.describe == Seq("2 users", "group team: agent, owner", "agent -> agent, owner; groups: team",
                             "owner -> agent, owner; groups: team"))
  }

  it should "refuse a malformed name, an empty group and one that is not a list" in {
    val es = errors(withGroups(""""bad name" = ["agent"], none = [], text = agent"""))
    assert(es.exists(_.contains("bad name")), es)
    assert(es.exists(_.contains("group 'none' has no member")), es)
    assert(es.exists(_.contains("group 'text'")), es)
  }

  it should "refuse a user's alias as a name, and an unknown member" in {
    val es = errors(withGroups("""owner = ["agent"], some = ["ghost"]"""))
    assert(es.exists(_.contains("'owner' is used more than once")), es)
    assert(es.exists(_.contains("group 'some' names an unknown user 'ghost'")), es)
  }

  it should "refuse two names that differ only in case" in {
    val es = errors(withGroups("""team = ["agent"], Team = ["owner"]"""))
    assert(es.exists(_.contains("'team' is used more than once")), es)
  }

  it should "refuse a group with more members than the limit" in {
    val es = errors(withGroups("""team = ["owner", "agent"]""").replace("access.default",
                                                                        "limits.max-group-members = 1\n  access.default"))
    assert(es.exists(e => e.contains("team") && e.contains("max-group-members")), es)
  }

  "the xmpp section" should "give Keryx's account, and users' addresses in lower case" in {
    val c = loaded(
      """keryx {
        |  access.default = ["*"]
        |  xmpp { jid = "Keryx@Example.org", password-secret = "xmpp-password", host = "chat.example.org", port = 5223 }
        |  users { owner { channels = ["xmpp:Owner@Example.org"] } }
        |}""".stripMargin)
    assert(c.xmpp.contains(XmppSettings("keryx@example.org", "xmpp-password", Some("chat.example.org"), 5223)))
    assert(c.requiredSecrets == Seq("xmpp-password"))
    assert(c.directory.identify(ChannelIdentity(ChannelKind.Xmpp, "owner@example.org")).contains(alias("owner")))
  }

  it should "be refused when incomplete or wrong, and be needed by users with xmpp channels" in {
    def withXmpp(section: String): List[String] =
      errors(s"""keryx { access.default = ["*"], $section
        users { owner { channels = ["xmpp:owner@example.org"] } } }""")
    assert(withXmpp("").exists(_.contains("no keryx.xmpp section")))
    assert(withXmpp("""xmpp { jid = "keryx@example.org" }""").exists(_.contains("needs jid and password-secret")))
    assert(withXmpp("""xmpp { jid = "example.org", password-secret = "x" }""").exists(_.contains("keryx.xmpp.jid")))
    assert(withXmpp("""xmpp { jid = "k@example.org", password-secret = "x", port = 5223 }""")
      .exists(_.contains("needs keryx.xmpp.host")))
    assert(errors(withUser("""owner { channels = ["xmpp"] }""")).exists(_.contains("xmpp:alice@example.org")))
  }

  "loading" should "refuse Telegram channels without a telegram section" in {
    assert(errors(withUser("""owner { channels = ["telegram:1"] }""")).exists(_.contains("telegram")))
  }

  it should "refuse a configuration without access.default" in {
    assert(errors("""keryx { users { agent { channels = ["mcp"], token-sha256 = """" + agentToken + """" } } }""")
      .exists(_.contains("access.default")))
  }

  it should "refuse an access list naming an unknown user" in {
    assert(errors(withUser("""agent { channels = ["mcp"], token-sha256 = """" + agentToken + """", may-write = ["ghost"] }"""))
      .exists(_.contains("ghost")))
  }

  it should "refuse a port outside 1 to 65535" in {
    assert(errors("keryx { http.port = 70000 }").exists(_.contains("port")))
  }

  it should "refuse a configuration without users" in {
    assert(errors("""keryx { access.default = ["*"], users {} }""").exists(_.contains("user")))
  }

  "the sample configuration" should "decode, with its sample secrets" in {
    val root    = Path.of(sys.props.getOrElse("user.dir", "."))
    val sample  = Iterator.iterate(root)(_.getParent).takeWhile(_ != null).map(_.resolve("keryx.sample.conf"))
      .find(Files.isRegularFile(_)).getOrElse(fail("keryx.sample.conf not found"))
    val config  = ConfigLoader.load(sample).fold(es => fail(es.mkString("\n")), identity)
    // A private copy: the repository's file is readable by all, which the POSIX check refuses.
    val copy = Files.createTempFile("keryx-secrets", ".conf")
    try
      Files.copy(sample.resolveSibling("secrets.sample.conf"), copy, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
      if Files.getFileStore(copy).supportsFileAttributeView("posix") then
        Files.setPosixFilePermissions(copy, PosixFilePermissions.fromString("rw-------"))
      val secrets = FileSecretStore.load(copy).fold(es => fail(es.mkString), identity)
      assert(ConfigLoader.missingSecrets(config, secrets).isEmpty)
    finally Files.deleteIfExists(copy)
  }

  "an api channel" should "need a token, which may have a scope, and take no address (F_0038)" in {
    def script(rest: String) = withUser(s"""script { channels = ["api"]$rest }""")
    val token = s""", token-sha256 = "$agentToken""""
    val c     = loaded(script(s"""$token, token-scope = "send""""))
    assert(c.directory.user(alias("script")).map(_.channels).contains(List(ChannelIdentity(ChannelKind.Api, "script"))))
    assert(c.tokens.get(agentToken).contains(Caller(alias("script"), Some(TokenScope.Send))))
    def reads(rest: String) = loaded(script(rest)).directory.user(alias("script")).map(_.readsMailbox)
    assert(Seq(s"""$token, token-scope = "send"""", s"""$token, token-scope = "read"""", token).map(reads) ==
             Seq(Some(false), Some(true), Some(true)))
    assert(errors(script("")).exists(_.contains("an api channel needs token-sha256")))
    assert(errors(script(s"""$token, token-scope = "all"""")).exists(_.contains("known: send, read")))
    assert(errors(withUser("""a { channels = ["telegram:7"], token-scope = "send" }"""))
      .exists(_.contains("token-scope needs token-sha256")))
    assert(errors(withUser(s"""a { channels = ["api:x"]$token }""")).exists(_.contains("write 'api'")))
  }

  "the retention" should "be 90 days, another figure of a day or more, or off (F_0040)" in {
    def keeping(t: String) = valid.replace("access.default", s"store.retention = $t\n  access.default")
    assert(loaded(valid).retention.contains(90.days))
    assert(loaded(keeping("2d")).retention.contains(2.days))
    assert(loaded(keeping("0")).retention.isEmpty)
    for bad <- Seq("1h", "-1d", "90", "soon") do assert(errors(keeping(bad)).exists(_.contains("store.retention")), bad)
  }

  "a webhook channel" should "need a safe URL and a secret of its own (F_0019)" in {
    val hook = "https://example.org/in?key=k3y"
    def program(channels: String, rest: String = """, webhook-secret = "hook"""") =
      withUser(s"""program { channels = [$channels]$rest }""")
    val c = loaded(program(s""""webhook:$hook""""))
    assert(c.directory.user(alias("program")).map(_.channels).contains(List(ChannelIdentity(ChannelKind.Webhook, hook))))
    assert(c.webhooks == Map(hook -> "hook"))
    assert(c.requiredSecrets == Seq("hook"))
    def refused(text: String, why: String): Unit =
      val es = errors(text)
      assert(es.exists(_.contains(why)) && !es.exists(_.contains("k3y")), es)
    refused(program(s""""webhook:$hook"""", ""), "needs webhook-secret")
    refused(program(""""webhook:http://example.org/in?key=k3y""""), "http is allowed only to this machine")
    refused(program(""""webhook""""), "needs a URL")
    refused(program(s""""webhook:$hook", "webhook:http://localhost/""""), "only one is allowed")
    refused(program(""""telegram:7""""), "webhook-secret needs a webhook channel")
    def two(urlB: String, secretB: String) = withUser(
      s"""a { channels = ["webhook:$hook"], webhook-secret = "hook" }, b { channels = ["webhook:$urlB"], webhook-secret = "$secretB" }""")
    refused(two("https://b.example/", "hook"), "same webhook-secret is given to several users: a, b")
    refused(two(hook, "other"), "the identity 'webhook' belongs to several users: a, b")
  }

  it should "have a secret that can sign, which is never quoted (F_0019)" in {
    val c = loaded(withUser("""program { channels = ["webhook:https://example.org/"], webhook-secret = "hook" }"""))
    assert(ConfigLoader.missingSecrets(c, _ => Some("whsec_MfKQ9r8GKYqrTwjUPD8ILPZIo2LaLaSw")).isEmpty)
    assert(ConfigLoader.missingSecrets(c, _ => None) == List("the secrets file has no 'hook'"))
    val weak = ConfigLoader.missingSecrets(c, _ => Some("s3cret"))
    assert(weak.exists(_.startsWith("the secret 'hook' must be")) && !weak.exists(_.contains("s3cret")), weak)
  }

  "the largest message" should "leave room for its request, up to six times as long (F_0059)" in {
    def limit(size: String) = valid.replace("access.default", s"limits.max-body-bytes = $size\n  access.default")
    assert(Keryx.requestBytes(loaded(limit("300M")).limits.maxBodyBytes) > 0)
    assert(errors(limit("400M")).exists(_.contains("max-body-bytes is too large")))
  }

  "the secrets file" should "provide its values by name and report a missing required secret" in {
    val file = Files.createTempFile("keryx-secrets", ".conf")
    try
      Files.writeString(file, """telegram-bot = "123:abc"""")
      val store = FileSecretStore.load(file).fold(es => fail(es.mkString), identity)
      assert(store.secret("telegram-bot").contains("123:abc"))
      assert(store.secret("other").isEmpty)
      val config = loaded(valid.replace("telegram-bot", "missing-one"))
      assert(ConfigLoader.missingSecrets(config, store).exists(_.contains("missing-one")))
    finally Files.deleteIfExists(file)
  }

  it should "never quote a secret when it cannot be read, but say near which line (F_0048)" in {
    val mistakes = Seq(
      """bot "s3cret"""", "bot = ${s3cret}", """bot = "s3cret""", "bot = s3cret:abc", "bot = s3cret$abc",
      """bot = "s3cret\q"""", """bot = "x" "s3cret" = "y"""")
    val file = Files.createTempFile("keryx-secrets", ".conf")
    try
      for mistake <- mistakes do
        Files.writeString(file, s"first = \"ok\"\n$mistake\n")
        val errors = FileSecretStore.load(file).left.getOrElse(fail(s"accepted: $mistake"))
        assert(!errors.exists(_.contains("s3cret")), mistake)
        assert(errors.exists(_.matches("(?s).*near line [23]:.*")), mistake)
    finally Files.deleteIfExists(file)
  }

  it should "be refused when group or others may read it, where permissions are POSIX" in {
    val file = Files.createTempFile("keryx-secrets", ".conf")
    try
      assume(Files.getFileStore(file).supportsFileAttributeView("posix"), "no POSIX permissions here")
      Files.writeString(file, """a = "b"""")
      Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-r--r--"))
      assert(FileSecretStore.load(file).isLeft)
    finally Files.deleteIfExists(file)
  }

  it should "refuse a value that is not text" in {
    val file = Files.createTempFile("keryx-secrets", ".conf")
    try
      Files.writeString(file, "a { b = 1 }, c = [1]")
      assert(FileSecretStore.load(file).isLeft)
    finally Files.deleteIfExists(file)
  }
