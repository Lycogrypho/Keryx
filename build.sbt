// Keryx: a message relay between users over chat channels, MCP and HTTP (DesignNotes.md DN1).
//
// Modules are split by third-party stack, so each stack and its licence stays where it is used
// (DN15, F_0003). `core` is pure and depends on nothing, so it can later move into a
// cross-built Scala.js module unchanged (DN11). Each adapter and `mcp` see only `core`; `app`
// alone knows every module.

ThisBuild / scalaVersion := "3.10.1"
ThisBuild / organization := "it.grypho"
ThisBuild / licenses     := List(License.Apache2)

// JDK 25 is the floor (DN15): `-release` makes the class files and the JDK API used say so.
lazy val JdkFloor = 25

ThisBuild / scalacOptions ++= Seq("-deprecation", "-feature", "-release", JdkFloor.toString)

// These keys are read by the IntelliJ sbt import only, not by any sbt task.
Global / excludeLintKeys ++= Set(idePackagePrefix, ideOutputDirectory)

lazy val ScalaTestVersion = "3.2.20"
lazy val SmackVersion     = "4.5.1"
lazy val JacksonVersion   = "3.2.4"
lazy val TapirVersion     = "1.14.5"

/** The settings every module shares: its package prefix, the IDE's own output folders and the test
 *  framework. An IDE build deletes the classes it knows of; in sbt's folders, sbt then caches what is
 *  left as a complete result (D_0046). The IDE's folders are outside the module's target, so that
 *  sbt's `clean` leaves them alone. */
def module(id: String): Project =
  Project(id, file(id)).settings(
    name             := s"keryx-$id",
    idePackagePrefix := Some("it.grypho.scala.keryx"),
    Compile / ideOutputDirectory := Some((ThisBuild / baseDirectory).value / "target" / "idea" / id / "classes"),
    Test / ideOutputDirectory    := Some((ThisBuild / baseDirectory).value / "target" / "idea" / id / "test-classes"),
    publish / skip   := true,
    libraryDependencies += "org.scalatest" %% "scalatest" % ScalaTestVersion % Test
  )

lazy val core = module("core")

// Every other module sees core's test helpers (the `testkit` package) as well as core itself.
lazy val coreWithTests = core % "compile->compile;test->test"

lazy val engine = module("engine")
  .dependsOn(coreWithTests)
  .settings(
    // Structured concurrency on virtual threads (DN15, F_0008).
    libraryDependencies += "com.softwaremill.ox" %% "core" % "1.1.3"
  )
lazy val store = module("store")
  .dependsOn(coreWithTests)
  .settings(
    // SQLite through JDBC (DN12, F_0007).
    libraryDependencies += "org.xerial" % "sqlite-jdbc" % "3.50.3.0"
  )
lazy val http = module("http")
  .dependsOn(coreWithTests)
  .settings(
    // Embedded Jetty 12.1, ee11: Jakarta Servlet 6.1, which the MCP SDK's servlet needs (DN11, F_0010).
    libraryDependencies += "org.eclipse.jetty.ee11" % "jetty-ee11-servlet" % "12.1.16",
    // The web API, defined once with Tapir, and its documentation page (DN11, F_0038).
    libraryDependencies ++= Seq("tapir-server", "tapir-json-upickle", "tapir-swagger-ui-bundle")
      .map("com.softwaremill.sttp.tapir" %% _ % TapirVersion)
  )
lazy val mcp = module("mcp")
  .dependsOn(coreWithTests)
  .settings(
    // The official MCP Java SDK (DN10, F_0011). It brings Jackson 3.2.1, which has known vulnerabilities, so a
    // fixed Jackson is asked for here (F_0049): as dependencies, not `dependencyOverrides`, which `app` would
    // not inherit. McpRuntimeTest checks what the classpath carries. The servlet API is provided by Jetty,
    // through `http` in `app`.
    libraryDependencies ++= Seq(
      "io.modelcontextprotocol.sdk" % "mcp"                     % "2.2.1",
      "tools.jackson.core"          % "jackson-core"            % JacksonVersion,
      "tools.jackson.core"          % "jackson-databind"        % JacksonVersion,
      "tools.jackson.dataformat"    % "jackson-dataformat-yaml" % JacksonVersion,
      "jakarta.servlet"             % "jakarta.servlet-api"     % "6.1.0" % Provided
    )
  )
lazy val telegram = module("telegram")
  .dependsOn(coreWithTests)
  .settings(
    // The Bot API over plain HTTP (DN14, F_0012): sttp's sync backend and ujson for the JSON.
    libraryDependencies ++= Seq(
      "com.softwaremill.sttp.client4" %% "core"  % "4.2.0",
      "com.lihaoyi"                   %% "ujson" % "4.4.3"
    )
  )
lazy val xmpp = module("xmpp")
  .dependsOn(coreWithTests)
  .settings(
    // XMPP through Smack (DN14, F_0013). Its POMs list its own test libraries as compile dependencies,
    // left out here, and JXMPP and MiniDNS as version ranges, pinned here. None had an advisory on
    // osv.dev on 2026-12-29.
    libraryDependencies ++= Seq("smack-java11", "smack-tcp", "smack-extensions").map { m =>
      ("org.igniterealtime.smack" % m % SmackVersion).excludeAll(
        ExclusionRule("org.junit.jupiter"), ExclusionRule("org.junit.platform"), ExclusionRule("org.mockito"),
        ExclusionRule("org.assertj"), ExclusionRule("org.xmlunit"))
    } ++ Seq(
      "org.jxmpp"   % "jxmpp-core"   % "1.1.1",
      "org.jxmpp"   % "jxmpp-jid"    % "1.1.1",
      "org.minidns" % "minidns-core" % "2.0.0"
    )
  )
lazy val app = module("app")
  .dependsOn(coreWithTests, engine, store, http, mcp, telegram, xmpp)
  .settings(
    libraryDependencies ++= Seq(
      // The configuration file's HOCON reader (DN13, F_0005).
      "com.typesafe" % "config"      % "1.4.5",
      // Jetty and the MCP SDK log through SLF4J: routed to java.util.logging, where System.Logger
      // writes by default, so every line has one output (F_0036).
      "org.slf4j"    % "slf4j-jdk14" % "2.0.20"
    ),
    // The runnable jar (F_0036): `java -jar keryx.jar`. The MCP SDK finds its JSON mapper through
    // ServiceLoader, so the META-INF/services files of every jar are concatenated, never picked.
    assembly / mainClass       := Some("it.grypho.scala.keryx.app.Main"),
    assembly / assemblyJarName := "keryx.jar",
    assembly / assemblyMergeStrategy := {
      val inherited = (assembly / assemblyMergeStrategy).value
      {
        case PathList("META-INF", "services", _*) => MergeStrategy.concat
        case PathList("META-INF", "versions", _*) => MergeStrategy.first
        // The documentation page finds its files through this one (F_0038).
        case PathList("META-INF", "maven", "org.webjars", "swagger-ui", "pom.properties") => MergeStrategy.singleOrError
        case PathList("META-INF", "MANIFEST.MF")  => MergeStrategy.discard
        case PathList("META-INF", f) if Seq(".SF", ".DSA", ".RSA").exists(f.toUpperCase.endsWith) =>
          MergeStrategy.discard
        // Licence and notice files are kept, each under its jar's name.
        case PathList("META-INF", f) if f.toUpperCase.startsWith("LICENSE") || f.toUpperCase.startsWith("NOTICE") =>
          MergeStrategy.rename
        case "module-info.class" => MergeStrategy.discard
        case x                   => inherited(x)
      }
    }
  )

// A pure aggregate: `sbt test` covers every module, and nothing is published from here.
lazy val root = (project in file("."))
  .aggregate(core, engine, store, http, mcp, telegram, xmpp, app)
  .settings(
    name           := "keryx-root",
    publish / skip := true
  )
