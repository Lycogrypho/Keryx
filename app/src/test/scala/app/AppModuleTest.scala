package it.grypho.scala.keryx
package app

import org.scalatest.flatspec.AnyFlatSpec
import testkit.ClassFiles

/** F_0003: the module exists and compiles for the JDK floor. */
class AppModuleTest extends AnyFlatSpec:

  "the app module" should "emit class files for JDK 25" in {
    assert(ClassFiles.moduleMajorVersion("app") == ClassFiles.Jdk25)
  }
