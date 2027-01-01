package it.grypho.scala.keryx
package http

import core.*

import java.nio.charset.StandardCharsets.UTF_8
import java.security.MessageDigest
import java.util.HexFormat

/** Bearer-token authentication (DN4). Only the tokens' SHA-256 hashes are configured. A presented
 *  token is hashed and compared with every hash in constant time, without stopping at a match, so
 *  the time taken says nothing about the tokens.
 *  @param hashes each token's SHA-256, lower-case hex, with whom it authenticates; a malformed hash is
 *                ignored */
final class TokenAuth(hashes: Map[String, Caller]):

  private val entries: Seq[(Array[Byte], Caller)] =
    hashes.toSeq.collect { case (h, caller) if TokenAuth.Hash.matches(h) => (HexFormat.of.parseHex(h), caller) }

  /** Whom an `Authorization` header authenticates.
   *  @param authorization the header, if the request had one
   *  @return the user with the token's scope, or `None` for a missing, malformed or unknown token */
  def authenticate(authorization: Option[String]): Option[Caller] =
    authorization.flatMap(TokenAuth.bearer).flatMap { token =>
      val digest = TokenAuth.sha256(token)
      entries.foldLeft(Option.empty[Caller]) { case (found, (hash, caller)) =>
        if MessageDigest.isEqual(hash, digest) then Some(caller) else found
      }
    }

/** Token hashing and the `Bearer` scheme (RFC 6750). */
object TokenAuth:

  private val Hash   = "[0-9a-f]{64}".r
  private val Scheme = "bearer "

  /** A token's hash as the configuration holds it.
   *  @param token the token
   *  @return its SHA-256 over UTF-8, lower-case hex */
  def sha256Hex(token: String): String = HexFormat.of.formatHex(sha256(token))

  private def sha256(token: String): Array[Byte] =
    MessageDigest.getInstance("SHA-256").digest(token.getBytes(UTF_8))

  /** The token of a `Bearer` header, the scheme in any case.
   *  @param header the `Authorization` header
   *  @return the token, or `None` for another scheme or an empty token */
  def bearer(header: String): Option[String] =
    Option.when(header.regionMatches(true, 0, Scheme, 0, Scheme.length))(header.substring(Scheme.length).trim)
      .filter(_.nonEmpty)
