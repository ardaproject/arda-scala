package org.ardaproject.melian.router

import munit.FunSuite

class CompileErrorSpec extends FunSuite {

  test("GET with Json body does not compile") {
    val errors = compileErrors("""
      import org.ardaproject.eru.Eru
      import org.ardaproject.eru.http.*
      import org.ardaproject.melian.*
      import org.ardaproject.valar.Validator
      import org.ardaproject.sarati.ast.json.JsonValue
      import org.ardaproject.sarati.codec.{Decoder, Encoder}

      case class Payload(x: Int)
      given Decoder[JsonValue, Payload] = ???
      given Encoder[String, JsonValue] = ???
      given Validator[Payload] = ???
      import SaratiBridge.given

      Router.builder.get("/items", (p: Json[Payload]) => Eru.succeed(Ok("ok")))
    """)
    assert(errors.contains("GET"), s"Should mention GET: $errors")
    assert(errors.contains("does not allow a request body"), s"Should mention body constraint: $errors")
  }

  test("POST without body does not compile") {
    val errors = compileErrors("""
      import org.ardaproject.eru.Eru
      import org.ardaproject.eru.http.*
      import org.ardaproject.melian.*
      import org.ardaproject.sarati.ast.json.JsonValue
      import org.ardaproject.sarati.codec.Encoder

      given Encoder[String, JsonValue] = ???
      import SaratiBridge.given

      Router.builder.post("/items", () => Eru.succeed(Ok("ok")))
    """)
    assert(errors.contains("POST"), s"Should mention POST: $errors")
    assert(errors.contains("requires a request body"), s"Should mention body required: $errors")
  }

  test("HEAD with Json body does not compile") {
    val errors = compileErrors("""
      import org.ardaproject.eru.Eru
      import org.ardaproject.eru.http.*
      import org.ardaproject.melian.*
      import org.ardaproject.valar.Validator
      import org.ardaproject.sarati.ast.json.JsonValue
      import org.ardaproject.sarati.codec.{Decoder, Encoder}

      case class Payload(x: Int)
      given Decoder[JsonValue, Payload] = ???
      given Encoder[String, JsonValue] = ???
      given Validator[Payload] = ???
      import SaratiBridge.given

      Router.builder.head("/items", (p: Json[Payload]) => Eru.succeed(Ok("ok")))
    """)
    assert(errors.contains("HEAD"), s"Should mention HEAD: $errors")
    assert(errors.contains("does not allow a request body"), s"Should mention body constraint: $errors")
  }

  test("DELETE with Json body does not compile") {
    val errors = compileErrors("""
      import org.ardaproject.eru.Eru
      import org.ardaproject.eru.http.*
      import org.ardaproject.melian.*
      import org.ardaproject.valar.Validator
      import org.ardaproject.sarati.ast.json.JsonValue
      import org.ardaproject.sarati.codec.{Decoder, Encoder}

      case class Payload(x: Int)
      given Decoder[JsonValue, Payload] = ???
      given Encoder[String, JsonValue] = ???
      given Validator[Payload] = ???
      import SaratiBridge.given

      Router.builder.delete("/items", (p: Json[Payload]) => Eru.succeed(Ok("ok")))
    """)
    assert(errors.contains("DELETE"), s"Should mention DELETE: $errors")
    assert(errors.contains("does not allow a request body"), s"Should mention body constraint: $errors")
  }

  test("PUT without body does not compile") {
    val errors = compileErrors("""
      import org.ardaproject.eru.Eru
      import org.ardaproject.eru.http.*
      import org.ardaproject.melian.*
      import org.ardaproject.sarati.ast.json.JsonValue
      import org.ardaproject.sarati.codec.Encoder

      given Encoder[String, JsonValue] = ???
      import SaratiBridge.given

      Router.builder.put("/items", () => Eru.succeed(Ok("ok")))
    """)
    assert(errors.contains("PUT"), s"Should mention PUT: $errors")
    assert(errors.contains("requires a request body"), s"Should mention body required: $errors")
  }

  test("PATCH without body does not compile") {
    val errors = compileErrors("""
      import org.ardaproject.eru.Eru
      import org.ardaproject.eru.http.*
      import org.ardaproject.melian.*
      import org.ardaproject.sarati.ast.json.JsonValue
      import org.ardaproject.sarati.codec.Encoder

      given Encoder[String, JsonValue] = ???
      import SaratiBridge.given

      Router.builder.patch("/items", () => Eru.succeed(Ok("ok")))
    """)
    assert(errors.contains("PATCH"), s"Should mention PATCH: $errors")
    assert(errors.contains("requires a request body"), s"Should mention body required: $errors")
  }

  test("QUERY without body does not compile") {
    val errors = compileErrors("""
      import org.ardaproject.eru.Eru
      import org.ardaproject.eru.http.*
      import org.ardaproject.melian.*
      import org.ardaproject.sarati.ast.json.JsonValue
      import org.ardaproject.sarati.codec.Encoder

      given Encoder[String, JsonValue] = ???
      import SaratiBridge.given

      Router.builder.query("/items", () => Eru.succeed(Ok("ok")))
    """)
    assert(errors.contains("QUERY"), s"Should mention QUERY: $errors")
    assert(errors.contains("requires a request body"), s"Should mention body required: $errors")
  }

  test("mismatched path param count does not compile") {
    val errors = compileErrors("""
      import org.ardaproject.eru.Eru
      import org.ardaproject.eru.http.*
      import org.ardaproject.melian.*
      import org.ardaproject.sarati.ast.json.JsonValue
      import org.ardaproject.sarati.codec.Encoder

      given Encoder[String, JsonValue] = ???
      import SaratiBridge.given

      Router.builder.get("/users/:id/:name", (id: Path[String]) => Eru.succeed(Ok(id)))
    """)
    assert(errors.contains("path parameters do not match"), s"Should mention mismatch: $errors")
  }

  test("missing FromPathSegment does not compile with diagnostic") {
    val errors = compileErrors("""
      import org.ardaproject.eru.Eru
      import org.ardaproject.eru.http.*
      import org.ardaproject.melian.*
      import org.ardaproject.sarati.ast.json.JsonValue
      import org.ardaproject.sarati.codec.Encoder

      case class CustomId(value: String)
      given Encoder[String, JsonValue] = ???
      import SaratiBridge.given

      Router.builder.get("/users/:id", (id: Path[CustomId]) => Eru.succeed(Ok("ok")))
    """)
    assert(errors.contains("FromPathSegment"), s"Should mention missing typeclass: $errors")
  }

  test("missing Validator for Json body does not compile") {
    val errors = compileErrors("""
      import org.ardaproject.eru.Eru
      import org.ardaproject.eru.http.*
      import org.ardaproject.melian.*
      import org.ardaproject.melian.extraction.FromHeader.BearerToken
      import org.ardaproject.sarati.ast.json.JsonValue
      import org.ardaproject.sarati.codec.{Decoder, Encoder}

      case class Cmd(name: String)
      given Decoder[JsonValue, Cmd] = ???
      given Encoder[String, JsonValue] = ???
      import SaratiBridge.given

      Router.builder.post("/items", (auth: Header[BearerToken], cmd: Json[Cmd]) => Eru.succeed(Ok("ok")))
    """)
    assert(errors.contains("Validator"), s"Should mention missing Validator: $errors")
  }

  test("duplicate path parameter name does not compile") {
    val errors = compileErrors("""
      import org.ardaproject.eru.Eru
      import org.ardaproject.eru.http.*
      import org.ardaproject.melian.*
      import org.ardaproject.sarati.ast.json.JsonValue
      import org.ardaproject.sarati.codec.Encoder

      given Encoder[String, JsonValue] = ???
      import SaratiBridge.given

      Router.builder.get("/a/:id/b/:id", (a: Path[String], b: Path[String]) => Eru.succeed(Ok(a)))
    """)
    assert(
      errors.contains("Duplicate parameter") || errors.contains("Invalid path template"),
      s"Should mention duplicate parameter or invalid path template: $errors"
    )
  }

  test("missing Decoder for Json body does not compile") {
    val errors = compileErrors("""
      import org.ardaproject.eru.Eru
      import org.ardaproject.eru.http.*
      import org.ardaproject.melian.*
      import org.ardaproject.melian.extraction.FromHeader.BearerToken
      import org.ardaproject.valar.Validator
      import org.ardaproject.sarati.ast.json.JsonValue
      import org.ardaproject.sarati.codec.Encoder

      case class Cmd(name: String)
      given Validator[Cmd] = ???
      given Encoder[String, JsonValue] = ???
      import SaratiBridge.given

      Router.builder.post("/items", (auth: Header[BearerToken], cmd: Json[Cmd]) => Eru.succeed(Ok("ok")))
    """)
    assert(errors.contains("Decoder[JsonValue"), s"Should mention missing Decoder: $errors")
  }

  test("duplicate same-type body markers do not compile (M26)") {
    // M26: melian-audit-findings-v2-2026-12-30.md and melian-closeout-decisions-2026-12-30.md.
    val errors = compileErrors("""
      import org.ardaproject.eru.Eru
      import org.ardaproject.eru.http.*
      import org.ardaproject.melian.*
      import org.ardaproject.sarati.ast.json.JsonValue
      import org.ardaproject.sarati.codec.Encoder

      case class Payload(x: Int)
      given Encoder[String, JsonValue] = ???
      import SaratiBridge.given

      Router.builder.post("/items", (a: Json[Payload], b: Json[Payload]) => Eru.succeed(Ok("ok")))
    """)
    assert(errors.contains("more than one request-body marker"), s"Should mention duplicate body marker: $errors")
    assert(errors.contains("Json[Payload]"), s"Should list the body markers: $errors")
    assert(errors.contains("Keep one body marker"), s"Should include a suggested fix: $errors")
  }

  test("duplicate mixed body markers do not compile (M26)") {
    // M26: melian-audit-findings-v2-2026-12-30.md and melian-closeout-decisions-2026-12-30.md.
    val jsonCoded = compileErrors("""
      import org.ardaproject.eru.Eru
      import org.ardaproject.eru.http.*
      import org.ardaproject.melian.*
      import org.ardaproject.sarati.ast.json.JsonValue
      import org.ardaproject.sarati.codec.Encoder

      case class Payload(x: Int)
      given Encoder[String, JsonValue] = ???
      import SaratiBridge.given

      Router.builder.post("/items", (a: Json[Payload], b: Coded[Payload]) => Eru.succeed(Ok("ok")))
    """)
    assert(jsonCoded.contains("more than one request-body marker"), s"Errors: $jsonCoded")
    assert(jsonCoded.contains("Json[Payload]"), s"Errors: $jsonCoded")
    assert(jsonCoded.contains("Coded[Payload]"), s"Errors: $jsonCoded")

    val formStream = compileErrors("""
      import org.ardaproject.eru.Eru
      import org.ardaproject.eru.http.*
      import org.ardaproject.melian.*
      import org.ardaproject.sarati.ast.json.JsonValue
      import org.ardaproject.sarati.codec.Encoder

      case class Payload(x: Int)
      given Encoder[String, JsonValue] = ???
      import SaratiBridge.given

      Router.builder.post("/items", (a: Form[Payload], b: BodyStream) => Eru.succeed(Ok("ok")))
    """)
    assert(formStream.contains("more than one request-body marker"), s"Errors: $formStream")
    assert(formStream.contains("Form[Payload]"), s"Errors: $formStream")
    assert(formStream.contains("BodyStream"), s"Errors: $formStream")
  }

  test("one body marker per route compiles for Json, Coded, Form, and BodyStream (M26 positive control)") {
    val jsonErrors = compileErrors("""
      import org.ardaproject.eru.Eru
      import org.ardaproject.eru.http.*
      import org.ardaproject.melian.*
      import org.ardaproject.melian.extraction.FormDecoder
      import org.ardaproject.melian.router.CodedDecoder
      import org.ardaproject.sarati.ast.json.JsonValue
      import org.ardaproject.sarati.ast.xml.XmlNode
      import org.ardaproject.sarati.ast.yaml.YamlValue
      import org.ardaproject.sarati.codec.{Decoder, Encoder}
      import org.ardaproject.valar.Validator
      import SaratiBridge.given

      case class Payload(x: Int)
      given Decoder[JsonValue, Payload] = ???
      given Decoder[XmlNode, Payload] = ???
      given Decoder[YamlValue, Payload] = ???
      given CodedDecoder[Payload] = ???
      given FormDecoder[Payload] = ???
      given Encoder[String, JsonValue] = ???
      given Validator[Payload] = ???

      Router.builder.post("/json", (p: Json[Payload]) => Eru.succeed(Ok("ok")))
    """)
    assertEquals(jsonErrors, "")

    val codedErrors = compileErrors("""
      import org.ardaproject.eru.Eru
      import org.ardaproject.eru.http.*
      import org.ardaproject.melian.*
      import org.ardaproject.melian.router.CodedDecoder
      import org.ardaproject.sarati.ast.json.JsonValue
      import org.ardaproject.sarati.codec.Encoder
      import org.ardaproject.valar.Validator
      import SaratiBridge.given

      case class Payload(x: Int)
      given CodedDecoder[Payload] = ???
      given Encoder[String, JsonValue] = ???
      given Validator[Payload] = ???

      Router.builder.post("/coded", (p: Coded[Payload]) => Eru.succeed(Ok("ok")))
    """)
    assertEquals(codedErrors, "")

    val formErrors = compileErrors("""
      import org.ardaproject.eru.Eru
      import org.ardaproject.eru.http.*
      import org.ardaproject.melian.*
      import org.ardaproject.melian.extraction.FormDecoder
      import org.ardaproject.sarati.ast.json.JsonValue
      import org.ardaproject.sarati.codec.Encoder
      import org.ardaproject.valar.Validator
      import SaratiBridge.given

      case class Payload(x: Int)
      given FormDecoder[Payload] = ???
      given Encoder[String, JsonValue] = ???
      given Validator[Payload] = ???

      Router.builder.post("/form", (p: Form[Payload]) => Eru.succeed(Ok("ok")))
    """)
    assertEquals(formErrors, "")

    val streamErrors = compileErrors("""
      import org.ardaproject.eru.Eru
      import org.ardaproject.eru.http.*
      import org.ardaproject.melian.*
      import org.ardaproject.sarati.ast.json.JsonValue
      import org.ardaproject.sarati.codec.Encoder
      import SaratiBridge.given

      given Encoder[String, JsonValue] = ???

      Router.builder.post("/stream", (p: BodyStream) => Eru.succeed(Ok("ok")))
    """)
    assertEquals(streamErrors, "")
  }

  test("GET with BodyStream is rejected by the method body constraint") {
    val errors = compileErrors("""
      import org.ardaproject.eru.Eru
      import org.ardaproject.eru.http.*
      import org.ardaproject.melian.*
      import org.ardaproject.sarati.ast.json.JsonValue
      import org.ardaproject.sarati.codec.Encoder
      import SaratiBridge.given

      given Encoder[String, JsonValue] = ???

      Router.builder.get("/stream", (p: BodyStream) => Eru.succeed(Ok("ok")))
    """)
    assert(errors.contains("GET"), s"Should mention GET: $errors")
    assert(errors.contains("does not allow a request body"), s"Should mention body constraint: $errors")
    assert(errors.contains("BodyStream"), s"Should list BodyStream in the hint: $errors")
  }

  test("a WebSocket route cannot declare a BodyStream marker") {
    val errors = compileErrors("""
      import org.ardaproject.eru.Eru
      import org.ardaproject.eru.http.*
      import org.ardaproject.melian.*

      val ws: BodyStream => WebSocketEndpoint[String, String] = _ => _ => Eru.succeed(())

      Router.builder.websocket("/ws", ws)
    """)
    assert(errors.replaceAll("\\s+", " ").contains("cannot carry a body"), s"Errors: $errors")
    assert(errors.contains("BodyStream"), s"Should list BodyStream in the rejection: $errors")
  }
}
