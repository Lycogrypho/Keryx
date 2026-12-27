package it.grypho.scala.keryx
package mcp

import org.scalatest.flatspec.AnyFlatSpec

/** F_0011: the JSON and reactive stack the MCP SDK runs on, as the build resolves it. The versions
 *  were checked against osv.dev on 2026-12-27 (R_0017); this suite fails if the resolution drifts
 *  below them or picks a pre-release. */
class McpRuntimeTest extends AnyFlatSpec:

  "the MCP runtime" should "carry Jackson 3.1.9 or later" in {
    val v = tools.jackson.databind.cfg.PackageVersion.VERSION
    assert(v.getMajorVersion == 3, s"$v")
    assert(v.getMinorVersion > 1 || (v.getMinorVersion == 1 && v.getPatchLevel >= 9), s"Jackson $v")
  }

  it should "carry a released Reactor, not a milestone or a release candidate" in {
    val version = Option(classOf[reactor.core.publisher.Flux[?]].getPackage).flatMap(p => Option(p.getImplementationVersion))
    version match
      case None    => fail("reactor-core carries no Implementation-Version")
      case Some(v) => assert(v.matches("""\d+\.\d+\.\d+"""), s"reactor-core $v")
  }
