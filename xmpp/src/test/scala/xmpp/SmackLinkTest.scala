package it.grypho.scala.keryx
package xmpp

import core.DeliveryOutcome.*
import org.scalatest.flatspec.AnyFlatSpec
import testkit.Eventually.eventually

import java.util.concurrent.ConcurrentLinkedQueue
import java.util.logging.{Handler, LogRecord, Logger}
import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*

/** F_0013: the connection to an XMPP server, against one on this machine. */
class SmackLinkTest extends AnyFlatSpec:

  private val quick = LinkSettings(firstWait = 50.millis, maxWait = 200.millis)

  /** Runs a test with a link to a server, and closes both. */
  private def linked(server: FakeXmppServer, settings: LinkSettings = quick, requireTls: Boolean = false)
                    (test: (SmackLink, () => Seq[IncomingChat]) => Unit): Unit =
    val got  = ConcurrentLinkedQueue[IncomingChat]()
    val link = SmackLink(XmppAccount("keryx@localhost", "pw", Some("127.0.0.1"), server.port), settings, requireTls)
    try
      link.start(got.add(_))
      test(link, () => got.asScala.toSeq)
    finally
      link.stop()
      server.close()

  /** Waits until the client has announced itself, after which the server may push messages. */
  private def online(server: FakeXmppServer): Unit =
    assert(eventually()(server.received("presence").nonEmpty))

  "a login" should "not ask for the contact list, which Keryx does not use (F_0054)" in {
    val server = FakeXmppServer()
    linked(server) { (link, _) =>
      online(server)
      link.send("owner@localhost", "x")
      assert(!server.received("iq").exists(_.contains("jabber:iq:roster")))
    }
  }

  /** Runs a test with what the connection logs. */
  private def logged(test: (() => Seq[String]) => Unit): Unit =
    val lines   = ConcurrentLinkedQueue[String]()
    val logger  = Logger.getLogger("keryx.xmpp")
    val handler = new Handler:
      override def publish(record: LogRecord): Unit = lines.add(record.getMessage)
      override def flush(): Unit                    = ()
      override def close(): Unit                    = ()
    logger.addHandler(handler)
    try test(() => lines.asScala.toSeq) finally logger.removeHandler(handler)

  it should "when refused, tell the operator what to check, without the password, and not hurry to try again (F_0063)" in {
    val server = FakeXmppServer(refusal = Some("not-authorized"))
    logged { lines =>
      linked(server, quick.copy(maxWait = 1.minute)) { (_, _) =>
        assert(eventually()(lines().nonEmpty))
        Thread.sleep(500)
        assert(lines() == Seq("xmpp: the server refused the login of keryx@localhost (not-authorized): " +
          "check the account, and its password in the secrets file"))
        assert(server.received("auth").size == 1)
      }
    }
  }

  it should "be tried again soon when the server only fails for now (F_0063)" in {
    val server = FakeXmppServer(refusal = Some("temporary-auth-failure"))
    linked(server, quick.copy(maxWait = 1.minute)) { (_, _) =>
      assert(eventually()(server.received("auth").size > 1))
    }
  }

  "a message" should "be sent once the server has taken it, under its XMPP ID" in {
    val server = FakeXmppServer()
    linked(server) { (link, _) =>
      online(server)
      val outcome = link.send("owner@localhost", "a < b & c")
      val sent    = server.received("message")
      assert(sent.size == 1)
      assert(sent.head.contains("a &lt; b &amp; c"))
      assert(outcome match { case Sent(Some(id)) => sent.head.contains(s"id='$id'"); case _ => false }, outcome)
    }
  }

  it should "fail for good on an error, and for now on an error that says to wait" in {
    val server = FakeXmppServer(Map("ghost@localhost" -> ("cancel", "service-unavailable"),
                                    "busy@localhost" -> ("wait", "resource-constraint")))
    linked(server) { (link, _) =>
      online(server)
      assert(link.send("ghost@localhost", "x") == Permanent("service-unavailable"))
      assert(link.send("busy@localhost", "x") == Transient("resource-constraint", None))
    }
  }

  it should "not fail on an error forged by somebody else" in {
    val server = FakeXmppServer(Map("owner@localhost" -> ("cancel", "gone")), Some("mallory@localhost/x"))
    linked(server) { (link, _) =>
      online(server)
      assert(link.send("owner@localhost", "x").isInstanceOf[Sent])
    }
  }

  it should "have an unknown outcome when the server does not answer" in {
    val server = FakeXmppServer()
    linked(server, quick.copy(replyTimeout = 3.seconds)) { (link, _) =>
      online(server)
      server.silent = true
      assert(link.send("owner@localhost", "x") == Ambiguous("no answer from the XMPP server"))
    }
  }

  it should "lose the characters XML cannot carry" in {
    assert(SmackLink.legal("bell\u0007 tab\t \ud83d\ude00 lone\ud83d") == "bell\ufffd tab\t \ud83d\ude00 lone\ufffd")
  }

  "a chat message" should "come in with its sender's address, without the resource" in {
    val server = FakeXmppServer()
    linked(server) { (_, got) =>
      online(server)
      server.push("<message type='chat' from='Owner@localhost/phone' id='a1'><body>/who</body></message>")
      assert(eventually()(got().nonEmpty))
      assert(got() == Seq(IncomingChat("owner@localhost", "/who")))
    }
  }

  "a native reply" should "come in with the ID it answers and without the quoted text" in {
    val server = FakeXmppServer()
    linked(server) { (_, got) =>
      online(server)
      server.push("<message type='chat' from='owner@localhost/phone' id='a2'><body>&gt; \ud83d\ude00 ok?\nyes</body>" +
        "<reply xmlns='urn:xmpp:reply:0' to='keryx@localhost' id='m7'/>" +
        "<fallback xmlns='urn:xmpp:fallback:0' for='urn:xmpp:reply:0'><body start='0' end='8'/></fallback></message>")
      assert(eventually()(got().nonEmpty))
      assert(got() == Seq(IncomingChat("owner@localhost", "yes", Some("m7"))))
    }
  }

  "an encrypted message" should "come in as such, without the text that stands in for it (F_0064)" in {
    val server = FakeXmppServer()
    linked(server) { (_, got) =>
      online(server)
      val omemo = "<encrypted xmlns='eu.siacs.conversations.axolotl'><header sid='1'><key rid='2'>AA==</key>" +
        "<iv>AA==</iv></header>"
      def push(content: String): Unit =
        server.push(s"<message type='chat' from='owner@localhost/phone' id='e1'>$content</message>")
      push(s"$omemo<payload>AA==</payload></encrypted><body>I sent you an OMEMO encrypted message</body>" +
        "<encryption xmlns='urn:xmpp:eme:0' name='OMEMO' namespace='eu.siacs.conversations.axolotl'/>")
      push(s"$omemo<payload>AA==</payload></encrypted>")
      push("<encryption xmlns='urn:xmpp:eme:0' namespace='urn:example:other'/><body>placeholder</body>")
      push(s"$omemo</encrypted>") // only keys, sent by the client on its own: there is no message in it
      push("<body>last</body>")
      assert(eventually()(got().exists(_.text == "last")))
      assert(got() == Seq.fill(3)(IncomingChat("owner@localhost", "", encrypted = true)) :+
        IncomingChat("owner@localhost", "last"))
    }
  }

  "a room's message, an error and an empty message" should "be ignored" in {
    val server = FakeXmppServer()
    linked(server) { (_, got) =>
      online(server)
      server.push("<message type='groupchat' from='room@localhost/owner'><body>/who</body></message>")
      server.push("<message type='error' from='owner@localhost' id='old'><body>/who</body><error type='cancel'>" +
        "<gone xmlns='urn:ietf:params:xml:ns:xmpp-stanzas'/></error></message>")
      server.push("<message type='chat' from='owner@localhost/phone'/>")
      server.push("<message type='chat' from='owner@localhost/phone'><body>last</body></message>")
      assert(eventually()(got().nonEmpty))
      assert(got().map(_.text) == Seq("last"))
    }
  }

  "a broken connection" should "be replaced" in {
    val server = FakeXmppServer()
    linked(server) { (link, _) =>
      online(server)
      assert(link.send("owner@localhost", "one").isInstanceOf[Sent])
      server.drop()
      assert(eventually()(link.send("owner@localhost", "two").isInstanceOf[Sent]))
    }
  }

  "a server that cannot be reached" should "make a send fail for now, and not hold up the stop" in {
    val server = FakeXmppServer()
    server.close()
    linked(server) { (link, _) =>
      assert(link.send("owner@localhost", "x") == Transient("not connected to the XMPP server", None))
    }
  }

  "a server without TLS" should "never get the password" in {
    val server = FakeXmppServer()
    linked(server, requireTls = true) { (link, _) =>
      assert(link.send("owner@localhost", "x") == Transient("not connected to the XMPP server", None))
      assert(server.received("stream:stream").nonEmpty)
      assert(server.received("auth").isEmpty)
    }
  }
