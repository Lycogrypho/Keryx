package it.grypho.scala.keryx
package xmpp

import org.scalatest.flatspec.AnyFlatSpec

/** F_0013: XMPP addresses in the configuration. */
class XmppAddressTest extends AnyFlatSpec:

  "an address" should "be brought to lower case" in {
    assert(XmppAddress.parse("Alice@Example.org") == Right("alice@example.org"))
  }

  it should "need a user and a server, and no resource" in {
    for bad <- Seq("example.org", "alice@", "@example.org", "", "alice@example.org/phone") do
      assert(XmppAddress.parse(bad).left.exists(_.contains(s"'$bad'")), bad)
  }

  "an account" should "not show its password" in {
    assert(!XmppAccount("keryx@example.org", "pass-word").toString.contains("pass-word"))
  }
