package it.grypho.scala.keryx
package testkit

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path}
import java.security.KeyStore
import javax.net.ssl.{SSLContext, TrustManagerFactory}
import scala.util.Using

/** PKCS#12 keystores for the tests of TLS, made by the JDK's own `keytool` (F_0041). */
object Keystores:

  /** The password of every keystore made here. */
  val Password: String = "test-password"

  private val Alias = "keryx"

  /** Makes a key with a self-signed certificate for `localhost` and `127.0.0.1`.
   *  @param file the keystore to create
   *  @return the file */
  def selfSigned(file: Path): Path =
    val keytool = Path.of(sys.props("java.home"), "bin", "keytool").toString
    val process = ProcessBuilder(keytool, "-genkeypair", "-alias", Alias, "-keyalg", "EC", "-dname", "CN=localhost",
                                 "-ext", "SAN=dns:localhost,ip:127.0.0.1", "-validity", "2", "-storetype", "PKCS12",
                                 "-storepass", Password, "-keystore", file.toString).redirectErrorStream(true).start()
    val output  = String(process.getInputStream.readAllBytes(), UTF_8)
    if process.waitFor() != 0 then throw IllegalStateException(s"keytool failed: $output")
    file

  /** The certificate of a keystore made here, alone in a new keystore: no private key.
   *  @param file the keystore made by [[selfSigned]]
   *  @return a keystore in memory */
  def certificateOnly(file: Path): KeyStore =
    val made = KeyStore.getInstance("PKCS12")
    Using.resource(Files.newInputStream(file))(made.load(_, Password.toCharArray))
    val trusted = KeyStore.getInstance("PKCS12")
    trusted.load(null, null)
    trusted.setCertificateEntry(Alias, made.getCertificate(Alias))
    trusted

  /** A client's TLS context that trusts the certificate of a keystore made here, and no other.
   *  @param file the keystore made by [[selfSigned]]
   *  @return the context */
  def trusting(file: Path): SSLContext =
    val factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm)
    factory.init(certificateOnly(file))
    val context = SSLContext.getInstance("TLS")
    context.init(null, factory.getTrustManagers, null)
    context
