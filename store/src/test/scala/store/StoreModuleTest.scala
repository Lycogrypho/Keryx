package it.grypho.scala.keryx
package store

import org.scalatest.flatspec.AnyFlatSpec
import testkit.ClassFiles

/** F_0003: the module exists and compiles for the JDK floor. */
class StoreModuleTest extends AnyFlatSpec:

  "the store module" should "emit class files for JDK 25" in {
    assert(ClassFiles.moduleMajorVersion("store") == ClassFiles.Jdk25)
  }
