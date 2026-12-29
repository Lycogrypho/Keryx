package it.grypho.scala.keryx
package http

import org.eclipse.jetty.util.ssl.SslContextFactory

import java.nio.file.{Files, Path}
import java.security.KeyStore
import scala.jdk.CollectionConverters.*
import scala.util.{Try, Using}

/** The server's private key and certificate for HTTPS (DN11). [[Tls.load]] opens them; the password is
 *  never shown.
 *  @param keyStore the open keystore, holding a private key
 *  @param password its password, and the key's */
final class Tls private (keyStore: KeyStore, password: String):

  /** Jetty's TLS settings over this key: its own defaults for protocols and ciphers. */
  private[http] def contextFactory: SslContextFactory.Server =
    val factory = SslContextFactory.Server()
    factory.setKeyStore(keyStore)
    factory.setKeyStorePassword(password)
    factory

/** Opens [[Tls]] values. */
object Tls:

  /** Opens a PKCS#12 keystore.
   *  @param file     the keystore
   *  @param password its password
   *  @return the key and certificate, or why they cannot be used, without the password */
  def load(file: Path, password: String): Either[String, Tls] =
    val chars = password.toCharArray
    if !Files.isReadable(file) then Left(s"cannot read the keystore $file")
    else
      val store = KeyStore.getInstance("PKCS12")
      Try(Using.resource(Files.newInputStream(file))(store.load(_, chars))).toEither
        .left.map(_ => s"cannot open the keystore $file: a wrong password, or not a PKCS#12 file")
        .flatMap { _ =>
          val usable = store.aliases.asScala.exists(a => store.isKeyEntry(a) && Try(store.getKey(a, chars)).isSuccess)
          Either.cond(usable, Tls(store, password), s"the keystore $file has no private key under its password")
        }
