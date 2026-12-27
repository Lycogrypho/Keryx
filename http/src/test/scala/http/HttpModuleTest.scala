package it.grypho.scala.keryx
package http

import org.scalatest.flatspec.AnyFlatSpec
import testkit.ClassFiles

/** F_0003: the module exists and compiles for the JDK floor. */
class HttpModuleTest extends AnyFlatSpec:

  "the http module" should "emit class files for JDK 25" in {
    assert(ClassFiles.moduleMajorVersion("http") == ClassFiles.Jdk25)
  }
