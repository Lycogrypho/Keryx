package it.grypho.scala.keryx
package xmpp

import org.scalatest.flatspec.AnyFlatSpec
import testkit.ClassFiles

/** F_0013: the module exists and compiles for the JDK floor. */
class XmppModuleTest extends AnyFlatSpec:

  "the xmpp module" should "emit class files for JDK 25" in {
    assert(ClassFiles.moduleMajorVersion("xmpp") == ClassFiles.Jdk25)
  }
