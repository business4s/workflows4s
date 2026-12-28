package workflows4s.skunk.postgres.testing

import workflows4s.skunk.ByteCodec

import java.io.*
import scala.util.Try

object JavaSerdeEventCodec {

  def get[T]: ByteCodec[T] = new ByteCodec[T] {
    override def read(bytes: Array[Byte]): Try[T] = Try {
      val bais = new ByteArrayInputStream(bytes)
      val ois  = new ObjectInputStream(bais)
      val obj  = ois.readObject()
      ois.close()
      obj.asInstanceOf[T]
    }

    override def write(event: T): Array[Byte] = {
      val baos = new ByteArrayOutputStream()
      val oos  = new ObjectOutputStream(baos)
      oos.writeObject(event)
      oos.close()
      baos.toByteArray
    }
  }
}
