package it.grypho.scala.keryx
package mcp

import org.scalatest.flatspec.AnyFlatSpec
import testkit.ClassFiles

/** F_0003: the module exists and compiles for the JDK floor. */
class McpModuleTest extends AnyFlatSpec:

  "the mcp module" should "emit class files for JDK 25" in {
    assert(ClassFiles.moduleMajorVersion("mcp") == ClassFiles.Jdk25)
  }
