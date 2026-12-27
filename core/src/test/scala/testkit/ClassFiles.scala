package it.grypho.scala.keryx
package testkit

import java.io.DataInputStream

/** Facts about the classes this build compiles, for the build's own tests (F_0003). */
object ClassFiles:

  /** The class-file major version that `-release 25` emits. */
  val Jdk25: Int = 69

  /** The class-file major version of a loaded class.
   *  @param cls a class compiled by this build
   *  @return the major version in its class file's header */
  def majorVersion(cls: Class[?]): Int =
    val resource = cls.getName.replace('.', '/') + ".class"
    val in = Option(cls.getClassLoader.getResourceAsStream(resource))
      .getOrElse(throw new IllegalStateException(s"no class file for ${cls.getName}"))
    val data = new DataInputStream(in)
    try
      require(data.readInt() == 0xCAFEBABE, s"${cls.getName} is not a class file")
      data.readUnsignedShort() // the minor version
      data.readUnsignedShort()
    finally data.close()

  /** The major version of a module's package object, which every module has.
   *  @param module the module's package name under `it.grypho.scala.keryx`
   *  @return the major version of its class file */
  def moduleMajorVersion(module: String): Int =
    majorVersion(Class.forName(s"it.grypho.scala.keryx.$module.package"))
