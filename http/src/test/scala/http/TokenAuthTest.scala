package it.grypho.scala.keryx
package http

import core.*
import org.scalatest.flatspec.AnyFlatSpec

/** F_0010: bearer tokens checked against their configured SHA-256 (DN4). */
class TokenAuthTest extends AnyFlatSpec:

  private def alias(s: String): UserAlias = UserAlias.parse(s).fold(e => fail(e), identity)

  private val auth = TokenAuth(Map(TokenAuth.sha256Hex("secret-a") -> Caller(alias("agent")),
                                   TokenAuth.sha256Hex("secret-o") -> Caller(alias("owner"))))

  "a token's hash" should "be its SHA-256 in lower-case hex" in {
    assert(TokenAuth.sha256Hex("abc") == "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad")
  }

  "token authentication" should "resolve a configured token to its user" in {
    assert(auth.authenticate(Some("Bearer secret-a")).contains(Caller(alias("agent"))))
    assert(auth.authenticate(Some("Bearer secret-o")).contains(Caller(alias("owner"))))
  }

  it should "give the token's scope with its user (F_0038)" in {
    val script = Caller(alias("agent"), Some(TokenScope.Send))
    assert(TokenAuth(Map(TokenAuth.sha256Hex("s") -> script)).authenticate(Some("Bearer s")).contains(script))
  }

  it should "take the scheme in any case" in {
    assert(auth.authenticate(Some("bearer secret-a")).contains(Caller(alias("agent"))))
  }

  it should "refuse a missing header, another scheme, an empty token and an unknown token" in {
    assert(auth.authenticate(None).isEmpty)
    assert(auth.authenticate(Some("Basic c2VjcmV0LWE=")).isEmpty)
    assert(auth.authenticate(Some("Bearer ")).isEmpty)
    assert(auth.authenticate(Some("Bearer secret-x")).isEmpty)
    assert(auth.authenticate(Some("secret-a")).isEmpty)
  }

  it should "ignore a configured hash that is not 64 hex characters" in {
    assert(TokenAuth(Map("zz" -> Caller(alias("agent")))).authenticate(Some("Bearer zz")).isEmpty)
  }
