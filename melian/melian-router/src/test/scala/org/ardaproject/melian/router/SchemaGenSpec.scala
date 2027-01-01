package org.ardaproject.melian.router

import munit.FunSuite

import org.ardaproject.eru.Eru
import org.ardaproject.eru.http.{Body, ChunkStream}
import org.ardaproject.melian.extraction.FromHeader.{Accept, BearerToken, ContentType}
import org.ardaproject.melian.schema.*
import org.ardaproject.melian.schema.{description, discriminator}
import org.ardaproject.melian.{Header, Ok, StreamResponse}
import org.ardaproject.sarati.ast.json.JsonValue
import org.ardaproject.sarati.codec.Encoder

enum GenStatus {
  case Active, Inactive
}

enum GenShape {
  case Circle(radius: Double)
  case Rectangle(width: Double, height: Double)
}

sealed trait GenPayment
case class GenCard(number: String) extends GenPayment
case class GenCash(amount: Double) extends GenPayment

@discriminator("kind")
@description("A discriminated shape")
enum GenTagged {
  case Small(size: Int)
  case Big(size: Int, label: String)
}

enum GenTree {
  case Node(children: List[GenTree])
  case Leaf
}

object CollisionA {
  case class Foo(a: String)
}

object CollisionB {
  case class Foo(b: Int, c: Boolean)
}

case class BuiltinFields(
  instant: java.time.Instant,
  amount: BigDecimal,
  attributes: Map[String, Int],
  tags: Set[Int],
  count: Byte,
  ratio: Float
)

class SchemaGenSpec extends FunSuite {

  private def containsRef(schema: TypeSchema): Boolean = schema match {
    case _: TypeSchema.Ref => true
    case TypeSchema.ArraySchema(items) => containsRef(items)
    case TypeSchema.OptionalSchema(inner) => containsRef(inner)
    case obj: TypeSchema.ObjectSchema => obj.fields.exists(f => containsRef(f.schema))
    case oneOf: TypeSchema.OneOfSchema => oneOf.variants.exists(containsRef)
    case _ => false
  }

  test("parameterless enum produces a string EnumSchema") {
    assertEquals(
      SchemaOf[GenStatus],
      TypeSchema.EnumSchema("GenStatus", Vector("Active", "Inactive"))
    )
  }

  test("ADT enum produces a tagged OneOfSchema with per-case ObjectSchema variants") {
    val schema = SchemaOf[GenShape]
    val expected = TypeSchema.OneOfSchema(
      "GenShape",
      Vector(
        TypeSchema.ObjectSchema(
          "Circle",
          Vector(
            FieldSchema("_type", TypeSchema.StringSchema, required = true),
            FieldSchema("radius", TypeSchema.DoubleSchema, required = true)
          )
        ),
        TypeSchema.ObjectSchema(
          "Rectangle",
          Vector(
            FieldSchema("_type", TypeSchema.StringSchema, required = true),
            FieldSchema("width", TypeSchema.DoubleSchema, required = true),
            FieldSchema("height", TypeSchema.DoubleSchema, required = true)
          )
        )
      ),
      Some("_type"),
      Map("Circle" -> "Circle", "Rectangle" -> "Rectangle")
    )
    assertEquals(schema, expected)
  }

  test("sealed trait hierarchy produces a tagged OneOfSchema over its case classes") {
    val schema = SchemaOf[GenPayment]
    val expected = TypeSchema.OneOfSchema(
      "GenPayment",
      Vector(
        TypeSchema.ObjectSchema(
          "GenCard",
          Vector(
            FieldSchema("_type", TypeSchema.StringSchema, required = true),
            FieldSchema("number", TypeSchema.StringSchema, required = true)
          )
        ),
        TypeSchema.ObjectSchema(
          "GenCash",
          Vector(
            FieldSchema("_type", TypeSchema.StringSchema, required = true),
            FieldSchema("amount", TypeSchema.DoubleSchema, required = true)
          )
        )
      ),
      Some("_type"),
      Map("GenCard" -> "GenCard", "GenCash" -> "GenCash")
    )
    assertEquals(schema, expected)
  }

  test("@discriminator and @description annotations configure the union") {
    val schema = SchemaOf[GenTagged]
    schema match {
      case oneOf: TypeSchema.OneOfSchema =>
        assertEquals(oneOf.discriminatorProperty, Some("kind"))
        assertEquals(oneOf.description, Some("A discriminated shape"))
        assert(oneOf.variants.forall {
          case TypeSchema.ObjectSchema(_, fields, _) =>
            fields.headOption.exists(f => f.name == "kind" && f.required)
          case _ => false
        })
        assertEquals(oneOf.mapping, Map("Small" -> "Small", "Big" -> "Big"))
      case other => fail(s"Expected OneOfSchema, got $other")
    }
  }

  test("recursive ADT cuts the cycle with a Ref") {
    val schema = SchemaOf[GenTree]
    schema match {
      case oneOf: TypeSchema.OneOfSchema =>
        assertEquals(oneOf.name, "GenTree")
        val node = oneOf.variants.collectFirst {
          case obj: TypeSchema.ObjectSchema if obj.name == "Node" => obj
        }.getOrElse(fail("Node variant missing"))
        val childrenField = node.fields.find(_.name == "children").getOrElse(fail("children field missing"))
        assertEquals(
          childrenField.schema,
          TypeSchema.ArraySchema(TypeSchema.Ref("GenTree"))
        )
      case other => fail(s"Expected OneOfSchema, got $other")
    }
  }

  test("anonymous union type produces an untagged inline OneOfSchema") {
    val schema = SchemaOf[Int | String]
    assertEquals(
      schema,
      TypeSchema.OneOfSchema(
        "",
        Vector(TypeSchema.IntSchema, TypeSchema.StringSchema),
        None,
        Map.empty
      )
    )
  }

  test("header parameters use FromHeader names and string schemas") {
    given Encoder[String, JsonValue] with {
      def encode(value: String): JsonValue = JsonValue.Str(value)
    }

    val handler: (Header[BearerToken], Header[ContentType], Header[Accept]) => Eru[Nothing, Ok[String]] =
      (_: Header[BearerToken], _: Header[ContentType], _: Header[Accept]) => Eru.succeed(Ok("ok"))

    val builder = Router.builder.get("/headers", handler)
    val params = builder.operationSchemas.head.parameters

    assertEquals(params.map(_.name), Vector("Authorization", "Content-Type", "Accept"))
    assertEquals(
      params.map(_.in),
      Vector(ParameterLocation.Header, ParameterLocation.Header, ParameterLocation.Header)
    )
    params.foreach { param =>
      assertEquals(param.schema, TypeSchema.StringSchema)
      assert(param.required, s"Header parameter ${param.name} must be required")
    }
  }

  test("builtin and unsupported types map to concrete or open schemas with no Refs") {
    assertEquals(SchemaOf[Byte], TypeSchema.IntSchema)
    assertEquals(SchemaOf[Short], TypeSchema.IntSchema)
    assertEquals(SchemaOf[Char], TypeSchema.StringSchema)
    assertEquals(SchemaOf[Float], TypeSchema.DoubleSchema)
    assertEquals(SchemaOf[java.time.Instant], TypeSchema.StringSchema)
    assertEquals(SchemaOf[java.time.LocalDate], TypeSchema.StringSchema)
    assertEquals(SchemaOf[BigDecimal], TypeSchema.DoubleSchema)
    assertEquals(SchemaOf[java.math.BigDecimal], TypeSchema.DoubleSchema)
    assertEquals(SchemaOf[BigInt], TypeSchema.DoubleSchema)
    assertEquals(SchemaOf[java.math.BigInteger], TypeSchema.DoubleSchema)
    assertEquals(SchemaOf[Map[String, Int]], TypeSchema.UnitSchema)
    assertEquals(SchemaOf[Set[Int]], TypeSchema.ArraySchema(TypeSchema.IntSchema))
    assertEquals(SchemaOf[Array[String]], TypeSchema.ArraySchema(TypeSchema.StringSchema))
  }

  test("case class with builtin fields has no field Ref") {
    val schema = SchemaOf[BuiltinFields]
    schema match {
      case obj: TypeSchema.ObjectSchema =>
        assertEquals(obj.fields.map(_.name), Vector("instant", "amount", "attributes", "tags", "count", "ratio"))
        assertEquals(
          obj.fields.map(_.schema),
          Vector(
            TypeSchema.StringSchema,
            TypeSchema.DoubleSchema,
            TypeSchema.UnitSchema,
            TypeSchema.ArraySchema(TypeSchema.IntSchema),
            TypeSchema.IntSchema,
            TypeSchema.DoubleSchema
          )
        )
        assert(!containsRef(schema), s"Builtin field schema must not contain a Ref: $schema")
      case other => fail(s"Expected ObjectSchema, got $other")
    }
  }

  test("raw Body and Ok[Body] remain the inline open schema escape hatch") {
    // M17 (melian-audit-findings-v2-2026-12-30.md; melian-closeout-decisions-2026-12-30.md) and
    // M23: raw Body/Ok[Body] stay an inline open schema for source compatibility; StreamResponse
    // is the first-class streaming/trailer wrapper and has its own metadata below.
    assertEquals(SchemaOf[Body], TypeSchema.UnitSchema)
    val handler: () => Eru[Nothing, Ok[Body]] = () => Eru.succeed(Ok(Body.text("hi")))
    val builder = Router.builder.get("/raw", handler)
    assertEquals(builder.operationSchemas.head.responseBody, Some(TypeSchema.UnitSchema))
  }

  test("StreamResponse schema is an inline open schema and route metadata documents wildcard media type (M23)") {
    // M23: melian-closeout-goal.md objective 4; melian-closeout-decisions-2026-12-30.md;
    // melian-audit-findings-v2-2026-12-30.md M23.
    assertEquals(SchemaOf[StreamResponse], TypeSchema.UnitSchema)
    val handler: () => Eru[Nothing, StreamResponse] = () => Eru.succeed(StreamResponse(Eru.succeed(ChunkStream.empty)))
    val builder = Router.builder.get("/stream", handler)
    val schema = builder.operationSchemas.head

    assertEquals(schema.responseStatus, 200)
    assertEquals(schema.responseBody, Some(TypeSchema.UnitSchema))
    assertEquals(schema.responseMediaTypes, Vector("*/*"))
    assert(schema.responseHeaders.isEmpty, s"Expected no documented response headers, got: ${schema.responseHeaders}")
  }

  test("BodyStream operation schema has an inline open request body and wildcard media type (M23)") {
    // M23: melian-closeout-goal.md objective 4; melian-closeout-decisions-2026-12-30.md.
    import org.ardaproject.melian.BodyStream

    val handler: BodyStream => Eru[Nothing, Ok[String]] = (_: BodyStream) => Eru.succeed(Ok("ok"))
    val builder = Router.builder.post("/stream", handler)
    val schema = builder.operationSchemas.head

    assertEquals(schema.requestBody, Some(TypeSchema.UnitSchema))
    assertEquals(schema.requestMediaTypes, Vector("*/*"))
  }

  test("distinct namespaces with the same simple name keep their own fields") {
    val first = SchemaOf[CollisionA.Foo]
    first match {
      case obj: TypeSchema.ObjectSchema =>
        assertEquals(obj.name, "Foo")
        assertEquals(obj.fields.map(_.name), Vector("a"))
      case other => fail(s"Expected CollisionA.Foo ObjectSchema, got $other")
    }
    val second = SchemaOf[CollisionB.Foo]
    second match {
      case obj: TypeSchema.ObjectSchema =>
        assertEquals(obj.name, "Foo")
        assertEquals(obj.fields.map(_.name), Vector("b", "c"))
      case other => fail(s"Expected CollisionB.Foo ObjectSchema, got $other")
    }
  }
}
