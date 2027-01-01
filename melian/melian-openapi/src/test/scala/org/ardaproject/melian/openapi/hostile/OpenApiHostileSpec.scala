package org.ardaproject.melian.openapi.hostile

import org.ardaproject.eru.http.hostile.HostileTestBase
import org.ardaproject.melian.extraction.FromHeader
import org.ardaproject.melian.extraction.FromHeader.{Accept, Authorization, BearerToken, ContentType}
import org.ardaproject.melian.openapi.OpenApiSpec
import org.ardaproject.melian.openapi.OpenApiSpec.Info
import org.ardaproject.melian.schema.*
import org.ardaproject.sarati.ast.json.{JsonValue, compactFormat, formatJson}

class OpenApiHostileSpec extends HostileTestBase {

  private def json(spec: JsonValue): String = formatJson(spec, compactFormat)

  private def op(
    path: String,
    method: String,
    parameters: Vector[ParameterSchema] = Vector.empty,
    requestBody: Option[TypeSchema] = None,
    requestMediaTypes: Vector[String] = Vector.empty,
    responseStatus: Int = 200,
    responseBody: Option[TypeSchema] = None,
    responseHeaders: Vector[ResponseHeaderSchema] = Vector.empty,
    isEventStream: Boolean = false,
    isWebSocket: Boolean = false,
    operationId: Option[String] = None,
    responseMediaTypes: Vector[String] = Vector.empty
  ): OperationSchema =
    OperationSchema(
      pathTemplate = path,
      method = method,
      parameters = parameters,
      requestBody = requestBody,
      requestMediaTypes = requestMediaTypes,
      responseStatus = responseStatus,
      responseBody = responseBody,
      responseHeaders = responseHeaders,
      isEventStream = isEventStream,
      isWebSocket = isWebSocket,
      operationId = operationId,
      responseMediaTypes = responseMediaTypes
    )

  private def generate(operations: Vector[OperationSchema]): JsonValue =
    OpenApiSpec.generate(Info("Hostile API", "1.0.0"), operations)

  private def field(value: JsonValue, key: String): JsonValue = value match {
    case JsonValue.Object(fields) => fields.getOrElse(key, fail(s"Missing key '$key' in $value"))
    case other => fail(s"Expected object, got: $other")
  }

  private def stringField(value: JsonValue, key: String): String = field(value, key) match {
    case JsonValue.Str(s) => s
    case other => fail(s"Expected string at '$key', got: $other")
  }

  private def arrayField(value: JsonValue, key: String): List[JsonValue] = field(value, key) match {
    case JsonValue.Array(items) => items
    case other => fail(s"Expected array at '$key', got: $other")
  }

  private def keys(value: JsonValue): Set[String] = value match {
    case JsonValue.Object(fields) => fields.keySet
    case other => fail(s"Expected object, got: $other")
  }

  private def stringValues(value: JsonValue): List[String] = value match {
    case JsonValue.Array(items) =>
      items.map {
        case JsonValue.Str(s) => s
        case other => fail(s"Expected string item, got: $other")
      }
    case other => fail(s"Expected array, got: $other")
  }

  private def stringListField(value: JsonValue, key: String): List[String] =
    stringValues(field(value, key))

  private def refsIn(value: JsonValue): List[String] = value match {
    case JsonValue.Object(fields) =>
      val nested = fields.values.toList.flatMap(refsIn)
      fields.get("$ref") match {
        case Some(JsonValue.Str(ref)) => ref :: nested
        case _ => nested
      }
    case JsonValue.Array(elements) => elements.flatMap(refsIn)
    case _ => Nil
  }

  private def danglingRefs(spec: JsonValue): List[String] = {
    val names = keys(field(field(spec, "components"), "schemas"))
    refsIn(spec).collect {
      case ref
          if ref.startsWith("#/components/schemas/") && !names.contains(ref.stripPrefix("#/components/schemas/")) =>
        ref
    }
  }

  private def assertNoDanglingRefs(spec: JsonValue): Unit = {
    val dangling = danglingRefs(spec)
    assert(dangling.isEmpty, s"Dangling component refs: ${dangling.mkString(", ")}")
  }

  private def operationAt(spec: JsonValue, path: String, methodField: String): JsonValue =
    field(field(field(spec, "paths"), path), methodField)

  private def responsesOf(spec: JsonValue, path: String, methodField: String): JsonValue =
    field(operationAt(spec, path, methodField), "responses")

  private def problemRef(response: JsonValue): String =
    stringField(
      field(field(field(response, "content"), "application/problem+json"), "schema"),
      "$ref"
    )

  test("punctuation-distinct operationIds are emitted and duplicate resolved operationIds are rejected") {
    requireHostileMode()

    val spec = generate(
      Vector(
        op("/a-b", "GET"),
        op("/a_b", "GET")
      )
    )
    val dashId = stringField(operationAt(spec, "/a-b", "get"), "operationId")
    val underscoreId = stringField(operationAt(spec, "/a_b", "get"), "operationId")
    assertEquals(dashId, "getAX2DB")
    assertEquals(underscoreId, "getAX5FB")
    assert(dashId != underscoreId, "Punctuation-distinct paths must produce distinct operationIds")

    val explicitDuplicate = Vector(
      op("/one", "GET", operationId = Some("dup-id")),
      op("/two", "GET", operationId = Some("dup-id"))
    )
    val explicitError = intercept[IllegalArgumentException](generate(explicitDuplicate))
    assert(explicitError.getMessage.contains("Duplicate operationId 'dup-id'"), explicitError.getMessage)

    val derivedCollision = Vector(
      op("/a-b", "GET"),
      op("/a_b", "GET", operationId = Some("getAX2DB"))
    )
    val collisionError = intercept[IllegalArgumentException](generate(derivedCollision))
    assert(collisionError.getMessage.contains("Duplicate operationId 'getAX2DB'"), collisionError.getMessage)
  }

  test("component collisions on shape and reserved FieldError or ProblemDetails names are rejected") {
    requireHostileMode()

    val collision = Vector(
      op(
        "/one",
        "GET",
        responseBody = Some(TypeSchema.ObjectSchema("Foo", Vector(FieldSchema("a", TypeSchema.StringSchema, true))))
      ),
      op(
        "/two",
        "GET",
        responseBody = Some(TypeSchema.ObjectSchema("Foo", Vector(FieldSchema("b", TypeSchema.IntSchema, true))))
      )
    )
    val collisionError = intercept[IllegalArgumentException](generate(collision))
    assert(collisionError.getMessage.contains("collides with a different schema"), collisionError.getMessage)

    List("FieldError", "ProblemDetails").foreach { reserved =>
      val operations = Vector(
        op(
          "/reserved",
          "GET",
          responseBody =
            Some(TypeSchema.ObjectSchema(reserved, Vector(FieldSchema("x", TypeSchema.StringSchema, true))))
        )
      )
      val error = intercept[IllegalArgumentException](generate(operations))
      assert(
        error.getMessage.contains("reserved for the built-in schema"),
        s"Reserved name $reserved was not rejected as reserved: ${error.getMessage}"
      )
    }

    val identical = Vector(
      op(
        "/one",
        "GET",
        responseBody = Some(TypeSchema.ObjectSchema("Foo", Vector(FieldSchema("a", TypeSchema.StringSchema, true))))
      ),
      op(
        "/two",
        "GET",
        responseBody = Some(TypeSchema.ObjectSchema("Foo", Vector(FieldSchema("a", TypeSchema.StringSchema, true))))
      )
    )
    val deduped = generate(identical)
    assert(keys(field(field(deduped, "components"), "schemas")).contains("Foo"))
    assertNoDanglingRefs(deduped)
  }

  test(
    "dangling-$ref validation covers builtins, streaming wrappers, FromHeader names, QUERY, conditional responses, and M24 shapes"
  ) {
    requireHostileMode()

    val headerParameters = Vector(
      ParameterSchema(FromHeader[Authorization].headerName, ParameterLocation.Header, TypeSchema.StringSchema, true),
      ParameterSchema(FromHeader[Accept].headerName, ParameterLocation.Header, TypeSchema.StringSchema, true),
      ParameterSchema(FromHeader[ContentType].headerName, ParameterLocation.Header, TypeSchema.StringSchema, true),
      ParameterSchema(FromHeader[BearerToken].headerName, ParameterLocation.Header, TypeSchema.StringSchema, true)
    )
    assertEquals(
      headerParameters.map(_.name).toList,
      List("Authorization", "Accept", "Content-Type", "Authorization")
    )

    val builtins = op(
      "/builtins",
      "GET",
      responseBody = Some(
        TypeSchema.ObjectSchema(
          "Builtins",
          Vector(
            FieldSchema("instant", TypeSchema.StringSchema, true),
            FieldSchema("bigDecimal", TypeSchema.DoubleSchema, true),
            FieldSchema("map", TypeSchema.UnitSchema, true),
            FieldSchema("set", TypeSchema.ArraySchema(TypeSchema.StringSchema), true),
            FieldSchema("byte", TypeSchema.IntSchema, true),
            FieldSchema("float", TypeSchema.DoubleSchema, true)
          )
        )
      )
    )
    val bodyRoute = op(
      "/body",
      "POST",
      requestBody = Some(TypeSchema.UnitSchema),
      requestMediaTypes = Vector("application/json"),
      responseBody = Some(TypeSchema.UnitSchema)
    )
    val bodyStreamRoute = op(
      "/body-stream",
      "POST",
      requestBody = Some(TypeSchema.UnitSchema),
      requestMediaTypes = Vector("*/*"),
      responseBody = Some(TypeSchema.StringSchema)
    )
    val streamRoute = op(
      "/stream",
      "GET",
      responseBody = Some(TypeSchema.UnitSchema),
      responseMediaTypes = Vector("*/*")
    )
    val headerRoute = op(
      "/headers",
      "GET",
      parameters = headerParameters,
      responseBody = Some(TypeSchema.StringSchema),
      responseMediaTypes = Vector("application/json")
    )
    val queryRoute = op(
      "/search",
      "QUERY",
      requestBody = Some(TypeSchema.StringSchema),
      requestMediaTypes = Vector("text/plain"),
      responseBody = Some(TypeSchema.StringSchema)
    )
    val websocketRoute = op(
      "/ws",
      "GET",
      responseStatus = 101,
      isWebSocket = true
    )

    val spec = generate(
      Vector(builtins, bodyRoute, bodyStreamRoute, streamRoute, headerRoute, queryRoute, websocketRoute)
    )
    assertNoDanglingRefs(spec)

    val builtinsResponse = field(
      field(field(field(spec, "paths"), "/builtins"), "get"),
      "responses"
    )
    val builtinsSchema = field(
      field(field(field(builtinsResponse, "200"), "content"), "application/json"),
      "schema"
    )
    assertEquals(field(builtinsSchema, "$ref"), JsonValue.Str("#/components/schemas/Builtins"))

    val bodyResponses = responsesOf(spec, "/body", "post")
    assertEquals(problemRef(field(bodyResponses, "415")), "#/components/schemas/ProblemDetails")
    val bodySchema = field(
      field(field(field(bodyResponses, "200"), "content"), "application/json"),
      "schema"
    )
    assertEquals(bodySchema, JsonValue.Object(Map.empty))

    val bodyStreamResponses = responsesOf(spec, "/body-stream", "post")
    assert(!keys(bodyStreamResponses).contains("415"), s"BodyStream route must omit 415: $bodyStreamResponses")
    val bodyStreamRequest = field(operationAt(spec, "/body-stream", "post"), "requestBody")
    val bodyStreamRequestContent = field(field(bodyStreamRequest, "content"), "*/*")
    assertEquals(field(bodyStreamRequestContent, "schema"), JsonValue.Object(Map.empty))
    val bodyStreamResponse = field(field(field(bodyStreamResponses, "200"), "content"), "application/json")
    assertEquals(stringField(field(bodyStreamResponse, "schema"), "type"), "string")

    val streamResponses = responsesOf(spec, "/stream", "get")
    assert(!keys(streamResponses).contains("406"), s"StreamResponse route must omit 406: $streamResponses")
    assert(!keys(streamResponses).contains("415"), s"StreamResponse route must omit 415: $streamResponses")
    val streamContent = field(field(field(streamResponses, "200"), "content"), "*/*")
    assertEquals(field(streamContent, "schema"), JsonValue.Object(Map.empty))

    val headerResponses = responsesOf(spec, "/headers", "get")
    assertEquals(problemRef(field(headerResponses, "406")), "#/components/schemas/ProblemDetails")
    val headerParams = arrayField(operationAt(spec, "/headers", "get"), "parameters")
    assertEquals(
      headerParams.map(p => stringField(p, "name")),
      List("Authorization", "Accept", "Content-Type", "Authorization")
    )
    assert(headerParams.forall(p => stringField(p, "in") == "header"), "All header parameters must map to in: header")

    val queryOperation = operationAt(spec, "/search", "x-query")
    assertEquals(stringField(queryOperation, "operationId"), "querySearch")
    assert(
      !keys(field(field(spec, "paths"), "/search")).contains("query"),
      "QUERY must not use the query path-item field"
    )

    val websocketResponses = responsesOf(spec, "/ws", "get")
    val upgradeRequired = field(websocketResponses, "426")
    val upgradeHeader = field(field(upgradeRequired, "headers"), "Upgrade")
    assertEquals(field(upgradeHeader, "required"), JsonValue.Bool(true))
    val upgradeBody = field(field(field(upgradeRequired, "content"), "text/plain"), "schema")
    assertEquals(stringField(upgradeBody, "type"), "string")

    val schemas = field(field(spec, "components"), "schemas")
    val fieldError = field(schemas, "FieldError")
    val branches = arrayField(fieldError, "oneOf")
    assertEquals(branches.size, 2)
    val extractionBranch = branches.head
    assertEquals(
      keys(field(extractionBranch, "properties")),
      Set("in", "field", "detail", "expected", "actual")
    )
    assertEquals(
      stringListField(field(field(extractionBranch, "properties"), "in"), "enum"),
      List("path", "query", "header")
    )
    assertEquals(
      stringListField(extractionBranch, "required"),
      List("in", "field", "detail")
    )

    val bodyBranch = branches(1)
    val bodyBranchProps = field(bodyBranch, "properties")
    assertEquals(stringField(field(bodyBranchProps, "in"), "const"), "body")
    assertEquals(
      stringListField(field(bodyBranchProps, "stage"), "enum"),
      List("parse", "decode", "validation", "body_missing", "unsupported_media_type", "not_acceptable")
    )
    assertEquals(
      stringListField(bodyBranch, "required"),
      List("in", "stage", "detail")
    )
    assert(keys(bodyBranchProps).contains("path"), s"Body branch missing path: $bodyBranchProps")
    assert(keys(bodyBranchProps).contains("code"), s"Body branch missing code: $bodyBranchProps")

    val problemDetails = field(schemas, "ProblemDetails")
    val problemProps = field(problemDetails, "properties")
    assertEquals(keys(problemProps), Set("type", "title", "detail", "errors"))
    assertEquals(
      stringListField(problemDetails, "required"),
      List("type", "title", "detail")
    )
    val errorsItems = field(field(problemProps, "errors"), "items")
    assertEquals(field(errorsItems, "$ref"), JsonValue.Str("#/components/schemas/FieldError"))

    // The runtime X-Melian-Warnings header is not documented in generated response headers (documented gap).
    val warningHeaders = refsIn(spec).filter(_.contains("X-Melian-Warnings")) ++ keysInResponseHeaders(spec)
      .filter(_.equalsIgnoreCase("X-Melian-Warnings"))
    assert(warningHeaders.isEmpty, s"X-Melian-Warnings must not appear in generated response headers: $warningHeaders")

    val danglingSpec = generate(Vector(op("/dangling", "GET", responseBody = Some(TypeSchema.Ref("Missing")))))
    assert(
      danglingRefs(danglingSpec).contains("#/components/schemas/Missing"),
      "Dangling-reference validator must detect a missing component"
    )
  }

  private def keysInResponseHeaders(spec: JsonValue): List[String] = spec match {
    case JsonValue.Object(fields) =>
      val nested = fields.toList.flatMap {
        case ("headers", JsonValue.Object(headerFields)) =>
          val inner = headerFields.keys.toList ++ headerFields.values.toList.flatMap(keysInResponseHeaders)
          inner
        case (_, value) => keysInResponseHeaders(value)
      }
      nested
    case JsonValue.Array(elements) => elements.toList.flatMap(keysInResponseHeaders)
    case _ => Nil
  }

  test("bounded large route set generates repeatably without dangling refs") {
    requireHostileMode()

    val operations = (0 until 200).map { i =>
      op(
        s"/r$i",
        "GET",
        responseBody = Some(
          TypeSchema.ObjectSchema(
            s"Resp$i",
            Vector(
              FieldSchema("id", TypeSchema.UuidSchema, true),
              FieldSchema("name", TypeSchema.StringSchema, true)
            )
          )
        )
      )
    }.toVector

    val first = json(generate(operations))
    val second = json(generate(operations))
    val third = json(generate(operations))
    assertEquals(second, first, "Second generation differed from the first")
    assertEquals(third, first, "Third generation differed from the first")

    val spec = generate(operations)
    assertNoDanglingRefs(spec)
    val paths = field(spec, "paths")
    assertEquals(keys(paths).size, 200)
    val ids = operations.map { operation =>
      stringField(operationAt(spec, operation.pathTemplate, "get"), "operationId")
    }
    assertEquals(ids.distinct.size, 200, s"Expected 200 distinct operationIds, got ${ids.distinct.size}")
  }
}
