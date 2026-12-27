package it.grypho.scala.keryx
package core

import org.scalatest.flatspec.AnyFlatSpec
import testkit.ClassFiles

/** F_0003: the module exists and compiles for the JDK floor. */
class CoreModuleTest extends AnyFlatSpec:

  "the core module" should "emit class files for JDK 25" in {
    assert(ClassFiles.moduleMajorVersion("core") == ClassFiles.Jdk25)
  }
