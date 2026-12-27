package it.grypho.scala.keryx
package telegram

import org.scalatest.flatspec.AnyFlatSpec
import testkit.ClassFiles

/** F_0003: the module exists and compiles for the JDK floor. */
class TelegramModuleTest extends AnyFlatSpec:

  "the telegram module" should "emit class files for JDK 25" in {
    assert(ClassFiles.moduleMajorVersion("telegram") == ClassFiles.Jdk25)
  }
