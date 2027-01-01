package org.ardaproject.melian.openapi

import munit.FunSuite

import org.ardaproject.eru.http.*
import org.ardaproject.melian.schema.*
import org.ardaproject.sarati.ast.json.{JsonValue, compactFormat, formatJson}

class OpenApiSpecSpec extends FunSuite {

  private def json(spec: JsonValue): String = formatJson(spec, compactFormat)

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

  private def simpleOperation(
    path: String,
    method: String = "GET",
    requestBody: Option[TypeSchema] = None,
    responseMediaTypes: Vector[String] = Vector.empty,
    isWebSocket: Boolean = false,
    operationId: Option[String] = None
  ): OperationSchema =
    OperationSchema(
      pathTemplate = path,
      method = method,
      parameters = Vector.empty,
      requestBody = requestBody,
      responseStatus = if isWebSocket then 101 else 200,
      responseBody = None,
      isEventStream = false,
      isWebSocket = isWebSocket,
      operationId = operationId,
      responseMediaTypes = responseMediaTypes
    )

  private val getRoute = OperationSchema(
    pathTemplate = "/users/:id",
    method = "GET",
    parameters = Vector(
      ParameterSchema("id", ParameterLocation.Path, TypeSchema.UuidSchema, required = true),
      ParameterSchema("page", ParameterLocation.Query, TypeSchema.IntSchema, required = true),
      ParameterSchema(
        "status",
        ParameterLocation.Query,
        TypeSchema.OptionalSchema(TypeSchema.StringSchema),
        required = false
      )
    ),
    requestBody = None,
    responseStatus = 200,
    responseBody = Some(
      TypeSchema.ObjectSchema(
        "User",
        Vector(
          FieldSchema("id", TypeSchema.UuidSchema, required = true),
          FieldSchema("name", TypeSchema.StringSchema, required = true),
          FieldSchema("email", TypeSchema.OptionalSchema(TypeSchema.StringSchema), required = false)
        )
      )
    ),
    isEventStream = false
  )

  private val postRoute = OperationSchema(
    pathTemplate = "/users",
    method = "POST",
    parameters = Vector(
      ParameterSchema("Authorization", ParameterLocation.Header, TypeSchema.StringSchema, required = true)
    ),
    requestBody = Some(
      TypeSchema.ObjectSchema(
        "CreateUser",
        Vector(
          FieldSchema("name", TypeSchema.StringSchema, required = true),
          FieldSchema("email", TypeSchema.StringSchema, required = true)
        )
      )
    ),
    responseStatus = 201,
    responseBody = Some(
      TypeSchema.ObjectSchema(
        "User",
        Vector(
          FieldSchema("id", TypeSchema.UuidSchema, required = true),
          FieldSchema("name", TypeSchema.StringSchema, required = true),
          FieldSchema("email", TypeSchema.OptionalSchema(TypeSchema.StringSchema), required = false)
        )
      )
    ),
    isEventStream = false
  )

  private val sseRoute = OperationSchema(
    pathTemplate = "/events/:id",
    method = "GET",
    parameters = Vector(
      ParameterSchema("id", ParameterLocation.Path, TypeSchema.UuidSchema, required = true)
    ),
    requestBody = None,
    responseStatus = 200,
    responseBody = None,
    isEventStream = true
  )

  private val info = OpenApiSpec.Info("Test API", "1.0.0", Some("A test"))

  test("generates valid OpenAPI 3.1 structure") {
    val spec = OpenApiSpec.generate(info, Vector(getRoute))
    val output = json(spec)

    assert(output.contains("\"openapi\":\"3.1.0\""), s"Missing version: $output")
    assert(output.contains("\"paths\""), s"Missing paths: $output")
  }

  test("info object carries the required title, version, and description") {
    val spec = OpenApiSpec.generate(info, Vector(getRoute))
    val output = json(spec)

    // OpenAPI 3.1 requires `title` and `version` on the Info object. Assert the
    // exact key, so a mislabelled field cannot pass.
    assert(output.contains("\"title\":\"Test API\""), s"Missing info.title: $output")
    assert(output.contains("\"version\":\"1.0.0\""), s"Missing info.version: $output")
    assert(output.contains("\"description\":\"A test\""), s"Missing info.description: $output")
  }

  test("GET route with path and query parameters") {
    val spec = OpenApiSpec.generate(info, Vector(getRoute))
    val output = json(spec)

    assert(output.contains("\"/users/{id}\""), s"Path not converted: $output")
    assert(output.contains("\"name\":\"id\""), s"Missing path param: $output")
    assert(output.contains("\"name\":\"page\""), s"Missing query param: $output")
    assert(output.contains("\"in\":\"path\""), s"Missing path location: $output")
    assert(output.contains("\"in\":\"query\""), s"Missing query location: $output")
  }

  test("optional primitive field renders as nullable type array") {
    // sarati serializes a `None` field as `{"key": null}` (key present, value
    // null). The spec must describe that: a nullable type, not a bare string.
    val rendered = OpenApiSpec.schemaToJson(TypeSchema.OptionalSchema(TypeSchema.StringSchema))
    rendered match {
      case JsonValue.Object(fields) =>
        assertEquals(
          fields.get("type"),
          Some(JsonValue.Array(List(JsonValue.Str("string"), JsonValue.Str("null")))),
          s"Optional String must render type: [\"string\",\"null\"], got: $rendered"
        )
      case other => fail(s"Expected object schema, got: $other")
    }
  }

  test("optional object ref renders as anyOf with null") {
    // A $ref cannot take a sibling `type: null` (it would be an unsatisfiable
    // intersection), so an optional object ref must use anyOf: [ref, null].
    val user = TypeSchema.ObjectSchema("User", Vector(FieldSchema("id", TypeSchema.UuidSchema, required = true)))
    val components = ComponentRegistry.from(
      Vector(
        OperationSchema(
          pathTemplate = "/u",
          method = "GET",
          parameters = Vector.empty,
          requestBody = None,
          responseStatus = 200,
          responseBody = Some(user),
          isEventStream = false
        )
      )
    )
    val rendered = OpenApiSpec.schemaToJson(TypeSchema.OptionalSchema(user), components)
    rendered match {
      case JsonValue.Object(fields) =>
        fields.get("anyOf") match {
          case Some(JsonValue.Array(branches)) =>
            assert(
              branches.contains(JsonValue.Object(Map("type" -> JsonValue.Str("null")))),
              s"anyOf must include a null branch: $rendered"
            )
            assert(
              branches.contains(JsonValue.Object(Map("$ref" -> JsonValue.Str("#/components/schemas/User")))),
              s"anyOf must include the \\$$ref branch: $rendered"
            )
          case _ => fail(s"Optional object ref must render anyOf, got: $rendered")
        }
      case other => fail(s"Expected object schema, got: $other")
    }
  }

  test("optional field is excluded from the required list") {
    // The getRoute User schema has an optional `email`; it must not appear in
    // `required`, while `id` and `name` must.
    val spec = OpenApiSpec.generate(info, Vector(getRoute))
    val output = json(spec)
    assert(output.contains("\"required\":[\"id\",\"name\"]"), s"email must be excluded from required: $output")
  }

  test("POST route with request body schema") {
    val spec = OpenApiSpec.generate(info, Vector(postRoute))
    val output = json(spec)

    assert(output.contains("\"requestBody\""), s"Missing requestBody: $output")
    assert(output.contains("\"application/json\""), s"Missing content type: $output")
    assert(output.contains("CreateUser") || output.contains("$ref"), s"Missing body schema ref: $output")
  }

  test("response schema references component") {
    val spec = OpenApiSpec.generate(info, Vector(getRoute))
    val output = json(spec)

    assert(output.contains("\"201\"") || output.contains("\"200\""), s"Missing status code: $output")
    assert(
      output.contains("#/components/schemas/User") || output.contains("\"User\""),
      s"Missing response schema: $output"
    )
  }

  test("components registry deduplicates schemas") {
    val spec = OpenApiSpec.generate(info, Vector(getRoute, postRoute))
    val output = json(spec)

    assert(output.contains("\"components\""), s"Missing components: $output")
    assert(output.contains("\"schemas\""), s"Missing schemas: $output")
    assert(output.contains("\"User\""), s"Missing User schema: $output")
    assert(output.contains("\"CreateUser\""), s"Missing CreateUser schema: $output")
  }

  test("EventStream route produces text/event-stream response") {
    val spec = OpenApiSpec.generate(info, Vector(sseRoute))
    val output = json(spec)

    assert(output.contains("\"text/event-stream\""), s"Missing event-stream content type: $output")
    assert(output.contains("Server-Sent Events"), s"Missing SSE description: $output")
  }

  test("multiple methods on same path are grouped") {
    val getUsers = OperationSchema(
      pathTemplate = "/users",
      method = "GET",
      parameters = Vector.empty,
      requestBody = None,
      responseStatus = 200,
      responseBody = Some(TypeSchema.ArraySchema(TypeSchema.StringSchema)),
      isEventStream = false
    )
    val spec = OpenApiSpec.generate(info, Vector(getUsers, postRoute))
    val output = json(spec)

    assert(output.contains("\"get\""), s"Missing GET method: $output")
    assert(output.contains("\"post\""), s"Missing POST method: $output")
  }

  test("enum schema produces string enum") {
    val routeWithEnum = OperationSchema(
      pathTemplate = "/items",
      method = "GET",
      parameters = Vector(
        ParameterSchema(
          "status",
          ParameterLocation.Query,
          TypeSchema.EnumSchema("Status", Vector("Active", "Inactive", "Archived")),
          required = true
        )
      ),
      requestBody = None,
      responseStatus = 200,
      responseBody = None,
      isEventStream = false
    )
    val spec = OpenApiSpec.generate(info, Vector(routeWithEnum))
    val output = json(spec)

    assert(output.contains("\"enum\""), s"Missing enum: $output")
    assert(output.contains("\"Active\""), s"Missing enum value: $output")
  }

  test("recursive type uses $ref instead of infinite nesting") {
    val treeSchema = TypeSchema.ObjectSchema(
      "TreeNode",
      Vector(
        FieldSchema("value", TypeSchema.StringSchema, required = true),
        FieldSchema("children", TypeSchema.ArraySchema(TypeSchema.Ref("TreeNode")), required = true)
      )
    )
    val route = OperationSchema(
      pathTemplate = "/tree",
      method = "GET",
      parameters = Vector.empty,
      requestBody = None,
      responseStatus = 200,
      responseBody = Some(treeSchema),
      isEventStream = false
    )
    val spec = OpenApiSpec.generate(info, Vector(route))
    val output = json(spec)

    assert(output.contains("#/components/schemas/TreeNode"), s"Missing ${"$"}ref for recursive type: $output")
    assert(output.contains("\"TreeNode\""), s"Missing component: $output")
  }

  test("annotations appear in generated schema") {
    val annotatedSchema = TypeSchema.ObjectSchema(
      "AnnotatedModel",
      Vector(
        FieldSchema(
          "name",
          TypeSchema.StringSchema,
          required = true,
          description = Some("Display name"),
          example = Some("My Widget")
        ),
        FieldSchema("count", TypeSchema.IntSchema, required = true, description = Some("Item count"), example = None),
        FieldSchema("tag", TypeSchema.StringSchema, required = false)
      ),
      description = Some("A model with annotations")
    )
    val route = OperationSchema(
      pathTemplate = "/annotated",
      method = "GET",
      parameters = Vector.empty,
      requestBody = None,
      responseStatus = 200,
      responseBody = Some(annotatedSchema),
      isEventStream = false
    )
    val spec = OpenApiSpec.generate(info, Vector(route))
    val output = json(spec)

    assert(output.contains("\"description\":\"Display name\""), s"Missing field description: $output")
    assert(output.contains("\"example\":\"My Widget\""), s"Missing field example: $output")
    assert(output.contains("\"description\":\"Item count\""), s"Missing count description: $output")
    assert(output.contains("\"description\":\"A model with annotations\""), s"Missing type description: $output")
  }

  test("response headers are documented") {
    val op = OperationSchema(
      pathTemplate = "/users",
      method = "POST",
      parameters = Vector.empty,
      requestBody = Some(
        TypeSchema.ObjectSchema("CreateUser", Vector(FieldSchema("name", TypeSchema.StringSchema, required = true)))
      ),
      requestMediaTypes = Vector("application/json"),
      responseStatus = 201,
      responseBody = Some(
        TypeSchema.ObjectSchema("User", Vector(FieldSchema("id", TypeSchema.UuidSchema, required = true)))
      ),
      responseHeaders = Vector(ResponseHeaderSchema("Location", Some("URI of the created resource"), required = true)),
      isEventStream = false
    )
    val spec = OpenApiSpec.generate(info, Vector(op))
    val output = json(spec)

    assert(output.contains("\"headers\""), s"Missing response headers: $output")
    assert(output.contains("\"Location\""), s"Missing Location header: $output")
    assert(output.contains("\"required\":true"), s"Location should be required: $output")
  }

  test("error responses are documented for every operation") {
    val spec = OpenApiSpec.generate(info, Vector(getRoute))
    val output = json(spec)

    assert(output.contains("\"400\""), s"Missing 400: $output")
    assert(output.contains("\"404\""), s"Missing 404: $output")
    assert(output.contains("\"405\""), s"Missing 405: $output")
    assert(output.contains("\"422\""), s"Missing 422: $output")
    assert(output.contains("\"500\""), s"Missing 500: $output")
    assert(output.contains("application/problem+json"), s"Missing problem+json: $output")
    assert(output.contains("ProblemDetails"), s"Missing ProblemDetails component: $output")
  }

  test("ProblemDetails errors reference the FieldError component") {
    // M16 decision (melian-closeout-decisions-2026-12-30.md, Confirmed items, M16) and audit v2
    // (melian-audit-findings-v2-2026-12-30.md, M16) align the components with M24's unified
    // extraction/body entries. The old path/detail/code FieldError shape and the status/instance
    // ProblemDetails properties are replaced.
    val spec = OpenApiSpec.generate(info, Vector(getRoute))
    val schemas = field(field(spec, "components"), "schemas")

    val problem = field(schemas, "ProblemDetails")
    val problemProps = field(problem, "properties")
    assertEquals(keys(problemProps), Set("type", "title", "detail", "errors"))
    assertEquals(stringListField(problem, "required"), List("type", "title", "detail"))
    assertEquals(stringField(field(problemProps, "type"), "format"), "uri-reference")
    val errorsProp = field(problemProps, "errors")
    assertEquals(stringField(errorsProp, "type"), "array")
    assertEquals(
      stringField(field(errorsProp, "items"), "$ref"),
      "#/components/schemas/FieldError"
    )

    val fieldError = field(schemas, "FieldError")
    val branches = arrayField(fieldError, "oneOf")
    assertEquals(branches.size, 2)

    val extraction = branches.head
    val extractionProps = field(extraction, "properties")
    assertEquals(keys(extractionProps), Set("in", "field", "detail", "expected", "actual"))
    val extractionIn = field(extractionProps, "in")
    assertEquals(stringField(extractionIn, "type"), "string")
    assertEquals(stringListField(extractionIn, "enum"), List("path", "query", "header"))
    List("field", "detail", "expected", "actual").foreach { key =>
      assertEquals(stringField(field(extractionProps, key), "type"), "string")
    }
    assertEquals(stringListField(extraction, "required"), List("in", "field", "detail"))

    val body = branches(1)
    val bodyProps = field(body, "properties")
    assertEquals(keys(bodyProps), Set("in", "stage", "path", "detail", "code"))
    val bodyIn = field(bodyProps, "in")
    assertEquals(stringField(bodyIn, "type"), "string")
    assertEquals(stringField(bodyIn, "const"), "body")
    assertEquals(
      stringListField(field(bodyProps, "stage"), "enum"),
      List("parse", "decode", "validation", "body_missing", "unsupported_media_type", "not_acceptable")
    )
    List("path", "detail", "code").foreach { key =>
      assertEquals(stringField(field(bodyProps, key), "type"), "string")
    }
    assertEquals(stringListField(body, "required"), List("in", "stage", "detail"))
  }

  test("request body renders multiple media types for Coded bodies") {
    val op = OperationSchema(
      pathTemplate = "/upload",
      method = "POST",
      parameters = Vector.empty,
      requestBody = Some(
        TypeSchema.ObjectSchema("Doc", Vector(FieldSchema("name", TypeSchema.StringSchema, required = true)))
      ),
      requestMediaTypes = Vector("application/json", "application/xml", "application/yaml"),
      responseStatus = 200,
      responseBody = None,
      isEventStream = false
    )
    val spec = OpenApiSpec.generate(info, Vector(op))
    val output = json(spec)

    assert(output.contains("application/json"), s"Missing json: $output")
    assert(output.contains("application/xml"), s"Missing xml: $output")
    assert(output.contains("application/yaml"), s"Missing yaml: $output")
  }

  test("Form request body renders form-urlencoded content type") {
    val op = OperationSchema(
      pathTemplate = "/login",
      method = "POST",
      parameters = Vector.empty,
      requestBody = Some(
        TypeSchema.ObjectSchema("LoginForm", Vector(FieldSchema("username", TypeSchema.StringSchema, required = true)))
      ),
      requestMediaTypes = Vector("application/x-www-form-urlencoded"),
      responseStatus = 200,
      responseBody = None,
      isEventStream = false
    )
    val spec = OpenApiSpec.generate(info, Vector(op))
    val output = json(spec)

    assert(output.contains("application/x-www-form-urlencoded"), s"Missing form-urlencoded: $output")
  }

  // --- Tagged unions (oneOf) ---

  private def circleVariant: TypeSchema.ObjectSchema = TypeSchema.ObjectSchema(
    "Circle",
    Vector(
      FieldSchema("_type", TypeSchema.StringSchema, required = true),
      FieldSchema("radius", TypeSchema.DoubleSchema, required = true)
    )
  )

  private def rectangleVariant: TypeSchema.ObjectSchema = TypeSchema.ObjectSchema(
    "Rectangle",
    Vector(
      FieldSchema("_type", TypeSchema.StringSchema, required = true),
      FieldSchema("width", TypeSchema.DoubleSchema, required = true),
      FieldSchema("height", TypeSchema.DoubleSchema, required = true)
    )
  )

  test("ADT enum emits oneOf with discriminator property and mapping") {
    val shapeUnion = TypeSchema.OneOfSchema(
      "Shape",
      Vector(circleVariant, rectangleVariant),
      Some("_type"),
      Map("Circle" -> "Circle", "Rectangle" -> "Rectangle")
    )
    val route = OperationSchema(
      pathTemplate = "/shapes",
      method = "GET",
      parameters = Vector.empty,
      requestBody = None,
      responseStatus = 200,
      responseBody = Some(shapeUnion),
      isEventStream = false
    )
    val spec = OpenApiSpec.generate(info, Vector(route))
    val output = json(spec)

    assert(output.contains("\"oneOf\""), s"Missing oneOf: $output")
    assert(output.contains("\"propertyName\":\"_type\""), s"Missing discriminator: $output")
    assert(
      output.contains("\"Circle\":\"#/components/schemas/Circle\"") &&
        output.contains("\"Rectangle\":\"#/components/schemas/Rectangle\""),
      s"Missing mapping: $output"
    )
    // Variants render as $refs inside oneOf...
    assert(
      output.contains(
        "\"oneOf\":[{\"$ref\":\"#/components/schemas/Circle\"},{\"$ref\":\"#/components/schemas/Rectangle\"}]"
      ),
      s"Missing variant refs: $output"
    )
    // ...and the union itself plus all variants are registered as components (no dangling refs).
    assert(output.contains("\"Shape\":{"), s"Missing Shape component: $output")
    assert(output.contains("\"Circle\":{"), s"Missing Circle component: $output")
    assert(output.contains("\"Rectangle\":{"), s"Missing Rectangle component: $output")
  }

  test("named union usage sites render as a $ref to the component") {
    val shapeUnion = TypeSchema.OneOfSchema(
      "Shape",
      Vector(circleVariant, rectangleVariant),
      Some("_type"),
      Map("Circle" -> "Circle", "Rectangle" -> "Rectangle")
    )
    val route = OperationSchema(
      pathTemplate = "/shapes/:id",
      method = "GET",
      parameters = Vector(ParameterSchema("id", ParameterLocation.Path, TypeSchema.UuidSchema, required = true)),
      requestBody = Some(shapeUnion),
      responseStatus = 200,
      responseBody = None,
      isEventStream = false
    )
    val spec = OpenApiSpec.generate(info, Vector(route))
    val output = json(spec)

    assert(
      output.contains("\"schema\":{\"$ref\":\"#/components/schemas/Shape\"}"),
      s"Request body should ${"$"}ref the named union: $output"
    )
  }

  test("@discriminator override changes the emitted property name") {
    val tagged = TypeSchema.OneOfSchema(
      "Tagged",
      Vector(
        TypeSchema.ObjectSchema(
          "Small",
          Vector(
            FieldSchema("kind", TypeSchema.StringSchema, required = true),
            FieldSchema("size", TypeSchema.IntSchema, required = true)
          )
        )
      ),
      Some("kind"),
      Map("Small" -> "Small")
    )
    val route = OperationSchema(
      pathTemplate = "/tagged",
      method = "GET",
      parameters = Vector.empty,
      requestBody = None,
      responseStatus = 200,
      responseBody = Some(tagged),
      isEventStream = false
    )
    val spec = OpenApiSpec.generate(info, Vector(route))
    val output = json(spec)

    assert(output.contains("\"propertyName\":\"kind\""), s"Expected custom discriminator property: $output")
    assert(!output.contains("\"_type\""), s"Default _type must not appear: $output")
  }

  test("anonymous union renders inline untagged oneOf with registered object variants") {
    val anonymous = TypeSchema.OneOfSchema(
      "",
      Vector(TypeSchema.IntSchema, TypeSchema.StringSchema),
      None,
      Map.empty
    )
    val route = OperationSchema(
      pathTemplate = "/search",
      method = "GET",
      parameters = Vector.empty,
      requestBody = None,
      responseStatus = 200,
      responseBody = Some(anonymous),
      isEventStream = false
    )
    val spec = OpenApiSpec.generate(info, Vector(route))
    val output = json(spec)

    assert(
      output.contains("\"oneOf\":[{\"type\":\"integer\",\"format\":\"int32\"},{\"type\":\"string\"}]"),
      s"Expected inline untagged oneOf: $output"
    )
    assert(!output.contains("\"discriminator\""), s"Anonymous union must be untagged: $output")
  }

  test("oneOf nested inside an object field registers its variants") {
    val envelope = TypeSchema.ObjectSchema(
      "Envelope",
      Vector(
        FieldSchema(
          "shape",
          TypeSchema.OneOfSchema(
            "Shape",
            Vector(circleVariant, rectangleVariant),
            Some("_type"),
            Map("Circle" -> "Circle", "Rectangle" -> "Rectangle")
          ),
          required = true
        )
      )
    )
    val route = OperationSchema(
      pathTemplate = "/envelope",
      method = "GET",
      parameters = Vector.empty,
      requestBody = None,
      responseStatus = 200,
      responseBody = Some(envelope),
      isEventStream = false
    )
    val spec = OpenApiSpec.generate(info, Vector(route))
    val output = json(spec)

    assert(output.contains("\"Circle\":{"), s"Missing Circle component: $output")
    assert(output.contains("\"Rectangle\":{"), s"Missing Rectangle component: $output")
    assert(output.contains("\"Shape\":{"), s"Missing Shape component: $output")
  }

  test("servers are rendered at the top level") {
    val spec = OpenApiSpec.generate(info.copy(servers = List("https://api.example.com")), Vector(getRoute))
    val output = json(spec)

    assert(output.contains("\"servers\""), s"Missing servers: $output")
    assert(output.contains("https://api.example.com"), s"Missing server URL: $output")
  }

  test("operation summary, description, and tags are rendered") {
    val op = OperationSchema(
      pathTemplate = "/users",
      method = "GET",
      parameters = Vector.empty,
      requestBody = None,
      responseStatus = 200,
      responseBody = None,
      isEventStream = false,
      summary = Some("List users"),
      description = Some("Returns all users"),
      tags = Vector("users", "admin")
    )
    val spec = OpenApiSpec.generate(info, Vector(op))
    val output = json(spec)

    assert(output.contains("\"summary\":\"List users\""), s"Missing summary: $output")
    assert(output.contains("\"description\":\"Returns all users\""), s"Missing description: $output")
    assert(output.contains("\"tags\""), s"Missing tags: $output")
    assert(output.contains("\"users\""), s"Missing tag users: $output")
    assert(output.contains("\"admin\""), s"Missing tag admin: $output")
  }

  // --- OpenApiRoutes ---

  test("spec handler serves JSON at configured path") {
    val spec = OpenApiSpec.generate(info, Vector(getRoute))
    val handler = OpenApiRoutes.specHandler(spec, "/openapi.json")
    val request = Request(Method.GET, Uri.http("localhost", path = "/openapi.json"), Headers.empty, Body.empty)
    val result = handler(request).unsafeRunSync()

    assert(result.isDefined, "Should match /openapi.json")
    val response = result.get
    assertEquals(response.status, StatusCode.Ok)
    assertEquals(response.headers.getFirst("Content-Type").map(_.value), Some("application/json"))
    val body = response.body match {
      case Body.Text(text, _, _) => text
      case other => fail(s"Expected text body, got: $other"); ""
    }
    assert(body.contains("\"openapi\":\"3.1.0\""), s"Missing version: $body")
  }

  test("spec handler returns None for non-matching path") {
    val spec = OpenApiSpec.generate(info, Vector(getRoute))
    val handler = OpenApiRoutes.specHandler(spec)
    val request = Request(Method.GET, Uri.http("localhost", path = "/users"), Headers.empty, Body.empty)
    val result = handler(request).unsafeRunSync()

    assert(result.isEmpty, "Should not match /users")
  }

  test("swagger UI handler serves HTML at /docs") {
    val handler = OpenApiRoutes.swaggerUiHandler()
    val request = Request(Method.GET, Uri.http("localhost", path = "/docs"), Headers.empty, Body.empty)
    val result = handler(request).unsafeRunSync()

    assert(result.isDefined, "Should match /docs")
    val response = result.get
    assertEquals(response.headers.getFirst("Content-Type").map(_.value), Some("text/html"))
    val body = response.body match {
      case Body.Text(text, _, _) => text
      case other => fail(s"Expected text body, got: $other"); ""
    }
    assert(body.contains("swagger-ui"), s"Missing Swagger UI: $body")
    assert(body.contains("/openapi.json"), s"Missing spec URL: $body")
  }

  test("middleware composes spec + UI + inner handler") {
    val spec = OpenApiSpec.generate(info, Vector(getRoute))
    val inner: Request[Body] => org.ardaproject.eru.Eru[HttpError, Response[Body]] = { _ =>
      org.ardaproject.eru.Eru.succeed(Response(StatusCode.Ok, Headers.empty, Body.text("inner")))
    }
    val composed = OpenApiRoutes.middleware(spec)(inner)

    val specReq = Request(Method.GET, Uri.http("localhost", path = "/openapi.json"), Headers.empty, Body.empty)
    val specResp = composed(specReq).unsafeRunSync()
    assertEquals(specResp.status, StatusCode.Ok)
    assertEquals(specResp.headers.getFirst("Content-Type").map(_.value), Some("application/json"))

    val docsReq = Request(Method.GET, Uri.http("localhost", path = "/docs"), Headers.empty, Body.empty)
    val docsResp = composed(docsReq).unsafeRunSync()
    assertEquals(docsResp.status, StatusCode.Ok)
    assertEquals(docsResp.headers.getFirst("Content-Type").map(_.value), Some("text/html"))

    val otherReq = Request(Method.GET, Uri.http("localhost", path = "/users"), Headers.empty, Body.empty)
    val otherResp = composed(otherReq).unsafeRunSync()
    val otherBody = otherResp.body match {
      case Body.Text(text, _, _) => text
      case _ => ""
    }
    assertEquals(otherBody, "inner")
  }

  test("explicit operationId is emitted, otherwise derived from method and path") {
    val explicit = getRoute.copy(operationId = Some("getUser"))
    val spec = OpenApiSpec.generate(info, Vector(explicit))
    val output = json(spec)
    assert(output.contains("\"operationId\":\"getUser\""), s"Missing explicit operationId: $output")

    val derived = OpenApiSpec.generate(info, Vector(getRoute))
    val derivedOutput = json(derived)
    assert(
      derivedOutput.contains("\"operationId\":\"getUsersById\""),
      s"Missing derived operationId: $derivedOutput"
    )
  }

  test("derived operationId is a valid identifier for odd paths") {
    val op = getRoute.copy(pathTemplate = "/workspaces/:workspaceId/posts/:postId", operationId = None)
    val spec = OpenApiSpec.generate(info, Vector(op))
    val output = json(spec)
    assert(
      output.contains("\"operationId\":\"getWorkspacesByWorkspaceIdPostsByPostId\""),
      s"Missing derived operationId: $output"
    )
  }

  test("negotiating routes document every response media type") {
    val negotiating =
      getRoute.copy(responseMediaTypes = Vector("application/json", "application/xml", "application/yaml"))
    val spec = OpenApiSpec.generate(info, Vector(negotiating))
    val output = json(spec)
    assert(output.contains("\"application/json\""), s"Missing json: $output")
    assert(output.contains("\"application/xml\""), s"Missing xml: $output")
    assert(output.contains("\"application/yaml\""), s"Missing yaml: $output")
  }

  test("WebSocket operations are marked with the x-websocket extension") {
    val wsOp = OperationSchema(
      pathTemplate = "/ws/:id",
      method = "GET",
      parameters = Vector.empty,
      requestBody = None,
      responseStatus = 101,
      responseBody = None,
      isEventStream = false,
      isWebSocket = true
    )
    val spec = OpenApiSpec.generate(info, Vector(wsOp))
    val output = json(spec)
    assert(output.contains("\"x-websocket\":true"), s"Missing x-websocket: $output")
  }

  test("Unauthorized and TooManyRequests operations document their required headers") {
    val op = OperationSchema(
      pathTemplate = "/secure",
      method = "GET",
      parameters = Vector.empty,
      requestBody = None,
      responseStatus = 401,
      responseBody = Some(TypeSchema.StringSchema),
      responseHeaders = Vector(
        ResponseHeaderSchema("WWW-Authenticate", Some("Authentication challenge"), required = true)
      ),
      isEventStream = false
    )
    val spec = OpenApiSpec.generate(info, Vector(op))
    val output = json(spec)
    assert(output.contains("\"401\""), s"Missing 401: $output")
    assert(output.contains("\"WWW-Authenticate\""), s"Missing WWW-Authenticate: $output")
  }

  test("path conversion preserves literal colons and converts parameter segments") {
    val spec = OpenApiSpec.generate(
      info,
      Vector(
        simpleOperation("/time/12:30"),
        simpleOperation("/users/:id"),
        simpleOperation("/clock/:zone/at/12:30")
      )
    )
    assertEquals(
      keys(field(spec, "paths")),
      Set("/time/12:30", "/users/{id}", "/clock/{zone}/at/12:30")
    )
  }

  test("QUERY operations use the x-query path-item extension field") {
    val spec = OpenApiSpec.generate(info, Vector(simpleOperation("/search/:term", method = "QUERY")))
    val pathItem = field(field(spec, "paths"), "/search/{term}")
    assertEquals(keys(pathItem), Set("x-query"))
    val op = field(pathItem, "x-query")
    assertEquals(stringField(op, "operationId"), "querySearchByTerm")
  }

  test("plain GET documents only the base standard error responses") {
    val responses = responsesOf(OpenApiSpec.generate(info, Vector(getRoute)), "/users/{id}", "get")
    assertEquals(keys(responses), Set("200", "400", "404", "405", "422", "500"))
  }

  test("body routes document 415 with ProblemDetails") {
    val responses = responsesOf(OpenApiSpec.generate(info, Vector(postRoute)), "/users", "post")
    val responseKeys = keys(responses)
    assert(responseKeys.contains("415"), s"Missing 415: $responses")
    assert(!responseKeys.contains("406") && !responseKeys.contains("426"), s"Unexpected 406/426: $responses")
    val response = field(responses, "415")
    assertEquals(stringField(response, "description"), "Unsupported Media Type")
    assertEquals(problemRef(response), "#/components/schemas/ProblemDetails")
  }

  test("open wildcard streaming body routes omit 415 and document wildcard request content (M23)") {
    // M23: melian-closeout-goal.md objective 4; melian-closeout-decisions-2026-12-30.md.
    val openStream = postRoute.copy(
      requestBody = Some(TypeSchema.UnitSchema),
      requestMediaTypes = Vector("*/*")
    )
    val spec = OpenApiSpec.generate(info, Vector(openStream))
    val responses = responsesOf(spec, "/users", "post")
    val responseKeys = keys(responses)
    assert(!responseKeys.contains("415"), s"Open streaming body must not document 415: $responses")
    assertEquals(responseKeys, Set("201", "400", "404", "405", "422", "500"))

    val requestBody = field(operationAt(spec, "/users", "post"), "requestBody")
    val content = field(requestBody, "content")
    assertEquals(keys(content), Set("*/*"))
    val schema = field(field(content, "*/*"), "schema")
    assertEquals(schema, JsonValue.Object(Map.empty))
  }

  test("StreamResponse routes document wildcard success content and omit 406 and 415 (M23)") {
    // M23: melian-closeout-goal.md objective 4; melian-closeout-decisions-2026-12-30.md;
    // melian-audit-findings-v2-2026-12-30.md M23.
    val streamOp = OperationSchema(
      pathTemplate = "/download",
      method = "GET",
      parameters = Vector.empty,
      requestBody = None,
      responseStatus = 200,
      responseBody = Some(TypeSchema.UnitSchema),
      responseMediaTypes = Vector("*/*"),
      isEventStream = false
    )
    val spec = OpenApiSpec.generate(info, Vector(streamOp))
    val responses = responsesOf(spec, "/download", "get")
    assertEquals(keys(responses), Set("200", "400", "404", "405", "422", "500"))

    val success = field(responses, "200")
    val content = field(success, "content")
    assertEquals(keys(content), Set("*/*"))
    assertEquals(field(field(content, "*/*"), "schema"), JsonValue.Object(Map.empty))

    val negotiatingKeys = keys(
      responsesOf(
        OpenApiSpec.generate(info, Vector(getRoute.copy(responseMediaTypes = Vector("application/json")))),
        "/users/{id}",
        "get"
      )
    )
    assert(negotiatingKeys.contains("406"), s"Negotiating route must still emit 406: $negotiatingKeys")

    List(
      Vector("application/json"),
      Vector("application/json", "application/xml", "application/yaml"),
      Vector("application/x-www-form-urlencoded")
    ).foreach { mediaTypes =>
      val bodyKeys = keys(
        responsesOf(
          OpenApiSpec.generate(info, Vector(postRoute.copy(requestMediaTypes = mediaTypes))),
          "/users",
          "post"
        )
      )
      assert(bodyKeys.contains("415"), s"Body route $mediaTypes must still emit 415: $bodyKeys")
    }
  }

  test("negotiating routes document 406 with ProblemDetails") {
    val negotiating = getRoute.copy(responseMediaTypes = Vector("application/json", "application/xml"))
    val responses = responsesOf(OpenApiSpec.generate(info, Vector(negotiating)), "/users/{id}", "get")
    val responseKeys = keys(responses)
    assert(responseKeys.contains("406"), s"Missing 406: $responses")
    assert(!responseKeys.contains("415") && !responseKeys.contains("426"), s"Unexpected 415/426: $responses")
    val response = field(responses, "406")
    assertEquals(stringField(response, "description"), "Not Acceptable")
    assertEquals(problemRef(response), "#/components/schemas/ProblemDetails")
  }

  test("WebSocket routes document 426 with Upgrade header and text body") {
    val wsOp = simpleOperation("/ws/:id", isWebSocket = true)
    val responses = responsesOf(OpenApiSpec.generate(info, Vector(wsOp)), "/ws/{id}", "get")
    val responseKeys = keys(responses)
    assert(responseKeys.contains("426"), s"Missing 426: $responses")
    assert(!responseKeys.contains("406") && !responseKeys.contains("415"), s"Unexpected 406/415: $responses")
    val response = field(responses, "426")
    assertEquals(stringField(response, "description"), "Upgrade Required")
    val upgrade = field(field(response, "headers"), "Upgrade")
    assertEquals(field(upgrade, "required"), JsonValue.Bool(true))
    assertEquals(stringField(field(upgrade, "schema"), "type"), "string")
    val textSchema = field(field(field(response, "content"), "text/plain"), "schema")
    assertEquals(stringField(textSchema, "type"), "string")
  }

  test("derived operationIds encode punctuation distinctly") {
    val spec = OpenApiSpec.generate(
      info,
      Vector(
        simpleOperation("/a-b"),
        simpleOperation("/ab"),
        simpleOperation("/p/:a-b"),
        simpleOperation("/q/:a_b")
      )
    )
    assertEquals(stringField(operationAt(spec, "/a-b", "get"), "operationId"), "getAX2DB")
    assertEquals(stringField(operationAt(spec, "/ab", "get"), "operationId"), "getAb")
    assertEquals(stringField(operationAt(spec, "/p/{a-b}", "get"), "operationId"), "getPByAX2DB")
    assertEquals(stringField(operationAt(spec, "/q/{a_b}", "get"), "operationId"), "getQByAX5FB")
  }

  test("duplicate resolved operationIds are rejected") {
    val first = simpleOperation("/x", method = "GET", operationId = Some("dupOp"))
    val second = simpleOperation("/y", method = "POST", operationId = Some("dupOp"))
    val explicit = intercept[IllegalArgumentException] {
      OpenApiSpec.generate(info, Vector(first, second))
    }
    assert(explicit.getMessage.contains("dupOp"), s"Message must name duplicate ID: ${explicit.getMessage}")
    assert(explicit.getMessage.contains("GET /x"), s"Message must name first operation: ${explicit.getMessage}")
    assert(explicit.getMessage.contains("POST /y"), s"Message must name second operation: ${explicit.getMessage}")

    val explicitVsDerived = simpleOperation("/foo", method = "GET", operationId = Some("getUsersById"))
    val collision = intercept[IllegalArgumentException] {
      OpenApiSpec.generate(info, Vector(explicitVsDerived, getRoute))
    }
    assert(
      collision.getMessage.contains("getUsersById"),
      s"Message must name duplicate ID: ${collision.getMessage}"
    )
    assert(collision.getMessage.contains("GET /foo"), s"Message must name explicit operation: ${collision.getMessage}")
    assert(
      collision.getMessage.contains("GET /users/:id"),
      s"Message must name derived operation: ${collision.getMessage}"
    )
  }

  test("dangling-reference validator detects a missing component") {
    val dangling = simpleOperation("/dangling").copy(responseBody = Some(TypeSchema.Ref("Missing")))
    val spec = OpenApiSpec.generate(info, Vector(dangling))
    assert(
      danglingRefs(spec).contains("#/components/schemas/Missing"),
      s"Validator must detect a missing component: $spec"
    )
  }

  test("generated specs contain no dangling component refs") {
    // M17 (melian-audit-findings-v2-2026-12-30.md; melian-closeout-decisions-2026-12-30.md):
    // builtin types render as concrete/open schemas, Body is an open placeholder until M23, and
    // recursive, union, and nested object schemas all resolve against components.
    val builtin = TypeSchema.ObjectSchema(
      "BuiltinFields",
      Vector(
        FieldSchema("instant", TypeSchema.StringSchema, required = true),
        FieldSchema("amount", TypeSchema.DoubleSchema, required = true),
        FieldSchema("attributes", TypeSchema.UnitSchema, required = true),
        FieldSchema("tags", TypeSchema.ArraySchema(TypeSchema.IntSchema), required = true),
        FieldSchema("count", TypeSchema.IntSchema, required = true),
        FieldSchema("ratio", TypeSchema.DoubleSchema, required = true)
      )
    )
    val tree = TypeSchema.ObjectSchema(
      "TreeNode",
      Vector(
        FieldSchema("value", TypeSchema.StringSchema, required = true),
        FieldSchema("children", TypeSchema.ArraySchema(TypeSchema.Ref("TreeNode")), required = true)
      )
    )
    val circle = TypeSchema.ObjectSchema(
      "Circle",
      Vector(
        FieldSchema("_type", TypeSchema.StringSchema, required = true),
        FieldSchema("radius", TypeSchema.DoubleSchema, required = true)
      )
    )
    val rectangle = TypeSchema.ObjectSchema(
      "Rectangle",
      Vector(
        FieldSchema("_type", TypeSchema.StringSchema, required = true),
        FieldSchema("width", TypeSchema.DoubleSchema, required = true),
        FieldSchema("height", TypeSchema.DoubleSchema, required = true)
      )
    )
    val shape = TypeSchema.OneOfSchema(
      "Shape",
      Vector(circle, rectangle),
      Some("_type"),
      Map("Circle" -> "Circle", "Rectangle" -> "Rectangle")
    )
    val treeAdt = TypeSchema.OneOfSchema(
      "GenTree",
      Vector(
        TypeSchema.ObjectSchema(
          "Node",
          Vector(
            FieldSchema("_type", TypeSchema.StringSchema, required = true),
            FieldSchema("children", TypeSchema.ArraySchema(TypeSchema.Ref("GenTree")), required = true)
          )
        ),
        TypeSchema.ObjectSchema(
          "Leaf",
          Vector(FieldSchema("_type", TypeSchema.StringSchema, required = true))
        )
      ),
      Some("_type"),
      Map("Node" -> "Node", "Leaf" -> "Leaf")
    )
    val child = TypeSchema.ObjectSchema("Child", Vector(FieldSchema("name", TypeSchema.StringSchema, required = true)))
    val parent = TypeSchema.ObjectSchema(
      "Parent",
      Vector(
        FieldSchema("child", child, required = true),
        FieldSchema("shape", shape, required = true),
        FieldSchema("children", TypeSchema.ArraySchema(child), required = true)
      )
    )
    val operations = Vector(
      simpleOperation("/builtins").copy(responseBody = Some(builtin)),
      simpleOperation("/tree").copy(responseBody = Some(tree)),
      simpleOperation("/tree-adt").copy(responseBody = Some(treeAdt)),
      simpleOperation("/shapes").copy(responseBody = Some(shape)),
      simpleOperation("/parents").copy(responseBody = Some(parent)),
      simpleOperation("/raw").copy(responseBody = Some(TypeSchema.UnitSchema))
    )
    val spec = OpenApiSpec.generate(info, operations)
    assertNoDanglingRefs(spec)
  }

  test("same-named components with different shapes are rejected") {
    val first = TypeSchema.ObjectSchema("Foo", Vector(FieldSchema("a", TypeSchema.StringSchema, required = true)))
    val second = TypeSchema.ObjectSchema("Foo", Vector(FieldSchema("b", TypeSchema.IntSchema, required = true)))
    val error = intercept[IllegalArgumentException] {
      OpenApiSpec.generate(
        info,
        Vector(
          simpleOperation("/first").copy(responseBody = Some(first)),
          simpleOperation("/second").copy(responseBody = Some(second))
        )
      )
    }
    assert(error.getMessage.contains("Foo"), s"Message must name colliding component: ${error.getMessage}")
    assert(error.getMessage.contains("uniquely named"), s"Message must state unique naming: ${error.getMessage}")
  }

  test("same-named identical components deduplicate without error") {
    val first = TypeSchema.ObjectSchema("Foo", Vector(FieldSchema("a", TypeSchema.StringSchema, required = true)))
    val second = TypeSchema.ObjectSchema("Foo", Vector(FieldSchema("a", TypeSchema.StringSchema, required = true)))
    val spec = OpenApiSpec.generate(
      info,
      Vector(
        simpleOperation("/first").copy(responseBody = Some(first)),
        simpleOperation("/second").copy(responseBody = Some(second))
      )
    )
    val schemas = field(field(spec, "components"), "schemas")
    val foo = field(schemas, "Foo")
    assertEquals(keys(field(foo, "properties")), Set("a"))
  }

  test("object and union with the same component name are rejected") {
    val obj = TypeSchema.ObjectSchema("Foo", Vector(FieldSchema("a", TypeSchema.StringSchema, required = true)))
    val union = TypeSchema.OneOfSchema(
      "Foo",
      Vector(TypeSchema.ObjectSchema("Bar", Vector(FieldSchema("_type", TypeSchema.StringSchema, required = true)))),
      Some("_type"),
      Map("Bar" -> "Bar")
    )
    val error = intercept[IllegalArgumentException] {
      OpenApiSpec.generate(
        info,
        Vector(
          simpleOperation("/object").copy(responseBody = Some(obj)),
          simpleOperation("/union").copy(responseBody = Some(union))
        )
      )
    }
    assert(error.getMessage.contains("Foo"), s"Message must name colliding component: ${error.getMessage}")
  }

  test("user components cannot use reserved FieldError or ProblemDetails names") {
    val fieldError = TypeSchema.ObjectSchema(
      "FieldError",
      Vector(FieldSchema("detail", TypeSchema.StringSchema, required = true))
    )
    val fieldErrorError = intercept[IllegalArgumentException] {
      OpenApiSpec.generate(info, Vector(simpleOperation("/field-error").copy(responseBody = Some(fieldError))))
    }
    assert(
      fieldErrorError.getMessage.contains("FieldError"),
      s"Message must name reserved FieldError: ${fieldErrorError.getMessage}"
    )
    val problemDetails = TypeSchema.ObjectSchema(
      "ProblemDetails",
      Vector(FieldSchema("title", TypeSchema.StringSchema, required = true))
    )
    val problemDetailsError = intercept[IllegalArgumentException] {
      OpenApiSpec.generate(info, Vector(simpleOperation("/problem-details").copy(responseBody = Some(problemDetails))))
    }
    assert(
      problemDetailsError.getMessage.contains("ProblemDetails"),
      s"Message must name reserved ProblemDetails: ${problemDetailsError.getMessage}"
    )
  }

  test("nested component fields render as refs using the assembled registry") {
    val child = TypeSchema.ObjectSchema("Child", Vector(FieldSchema("name", TypeSchema.StringSchema, required = true)))
    val parent = TypeSchema.ObjectSchema(
      "Parent",
      Vector(
        FieldSchema("child", child, required = true),
        FieldSchema("children", TypeSchema.ArraySchema(child), required = true)
      )
    )
    val spec = OpenApiSpec.generate(info, Vector(simpleOperation("/parents").copy(responseBody = Some(parent))))
    val schemas = field(field(spec, "components"), "schemas")
    val parentProps = field(field(schemas, "Parent"), "properties")
    val childRef = JsonValue.Object(Map("$ref" -> JsonValue.Str("#/components/schemas/Child")))
    assertEquals(field(parentProps, "child"), childRef)
    assertEquals(field(field(parentProps, "children"), "items"), childRef)
    val childComponent = field(schemas, "Child")
    assertEquals(keys(field(childComponent, "properties")), Set("name"))
  }

  test("named schemas in parameters and response headers render as component refs") {
    val filter = TypeSchema.ObjectSchema("Filter", Vector(FieldSchema("q", TypeSchema.StringSchema, required = true)))
    val cursor =
      TypeSchema.ObjectSchema("Cursor", Vector(FieldSchema("next", TypeSchema.StringSchema, required = true)))
    val op = OperationSchema(
      pathTemplate = "/search",
      method = "GET",
      parameters = Vector(ParameterSchema("filter", ParameterLocation.Query, filter, required = true)),
      requestBody = None,
      responseStatus = 200,
      responseBody = Some(TypeSchema.StringSchema),
      responseHeaders = Vector(ResponseHeaderSchema("X-Cursor", schema = cursor)),
      isEventStream = false
    )
    val spec = OpenApiSpec.generate(info, Vector(op))
    val schemas = field(field(spec, "components"), "schemas")
    assert(keys(schemas).contains("Filter"), s"Missing Filter component: $spec")
    assert(keys(schemas).contains("Cursor"), s"Missing Cursor component: $spec")
    val operation = operationAt(spec, "/search", "get")
    val param = arrayField(operation, "parameters").head
    assertEquals(field(param, "schema"), JsonValue.Object(Map("$ref" -> JsonValue.Str("#/components/schemas/Filter"))))
    val headers = field(field(field(operation, "responses"), "200"), "headers")
    assertEquals(
      field(field(headers, "X-Cursor"), "schema"),
      JsonValue.Object(Map("$ref" -> JsonValue.Str("#/components/schemas/Cursor")))
    )
  }
}
