package it.grypho.scala.keryx
package engine

import org.scalatest.flatspec.AnyFlatSpec
import testkit.ClassFiles

/** F_0003: the module exists and compiles for the JDK floor. */
class EngineModuleTest extends AnyFlatSpec:

  "the engine module" should "emit class files for JDK 25" in {
    assert(ClassFiles.moduleMajorVersion("engine") == ClassFiles.Jdk25)
  }
