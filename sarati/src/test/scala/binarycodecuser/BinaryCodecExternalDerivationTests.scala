package binarycodecuser

import org.ardaproject.sarati.{SaratiCodec, SaratiError}

final case class CustomLeaf(value: Int)

object CustomLeaf {
  given SaratiCodec[CustomLeaf] = new SaratiCodec[CustomLeaf] {
    def encodeToArray(a: CustomLeaf): Array[Byte] = Array((a.value & 0xff).toByte)
    def decode(bytes: IArray[Byte], offset: Int): Either[SaratiError, (CustomLeaf, Int)] =
      (offset < bytes.length) match {
        case true => Right((CustomLeaf(bytes(offset).toInt), 1))
        case false => Left(SaratiError.Eof(offset))
      }
  }
}

final case class Wrapper(label: String, leaf: CustomLeaf) derives SaratiCodec

class BinaryCodecExternalDerivationTests extends munit.FunSuite {

  test("user-side derivation expands with a custom leaf codec field") {
    val codec = summon[SaratiCodec[Wrapper]]
    val value = Wrapper("x", CustomLeaf(7))
    val encoded = codec.encode(value)
    assertEquals(encoded.toSeq, Seq[Byte](0x01, 0x78, 0x07))
    assertEquals(
      codec.decode(encoded),
      Right((value, 3))
    )
  }
}
