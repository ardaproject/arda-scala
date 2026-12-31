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
}
