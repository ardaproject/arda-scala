package org.ardaproject.melian.router

import scala.quoted.*

import org.ardaproject.melian.MelianHeaders

object RouteMacros {

  def addRoute[H: Type](
    builder: Expr[RouterBuilder],
    path: Expr[String],
    handler: Expr[H],
    methodStr: Expr[String],
    operationId: Expr[String],
    summary: Expr[String],
    description: Expr[String],
    tags: Expr[String]
  )(using q: Quotes): Expr[RouterBuilder] = {
    import q.reflect.*

    val pathStr = path.valueOrAbort
    val method = methodStr.valueOrAbort
    val operationIdStr = operationId.value.getOrElse("")
    val summaryStr = summary.value.getOrElse("")
    val descriptionStr = description.value.getOrElse("")
    val tagsVec = tags.value.getOrElse("").split(",").map(_.trim).filter(_.nonEmpty).toVector

    val template = PathTemplate.parse(pathStr) match {
      case Right(p) => p
      case Left(e) => report.errorAndAbort(s"Invalid path template: $e")
    }

    val info = HandlerIntrospection.analyze[H]
    verifyPathParams(method, pathStr, template, info)
    verifySingleBodyMarker(method, pathStr, info)
    verifyMethodConstraints(method, pathStr, info)
    val templateParamNames = template.paramNames

    val methodExpr = method match {
      case "GET" => '{ org.ardaproject.eru.http.Method.GET }
      case "POST" => '{ org.ardaproject.eru.http.Method.POST }
      case "PUT" => '{ org.ardaproject.eru.http.Method.PUT }
      case "DELETE" => '{ org.ardaproject.eru.http.Method.DELETE }
      case "PATCH" => '{ org.ardaproject.eru.http.Method.PATCH }
      case "HEAD" => '{ org.ardaproject.eru.http.Method.HEAD }
      case "OPTIONS" => '{ org.ardaproject.eru.http.Method.OPTIONS }
      case "QUERY" => '{ org.ardaproject.eru.http.Method.QUERY }
      case _ => report.errorAndAbort(s"Unsupported HTTP method: $method")
    }

    val (_, returnType) = HandlerIntrospection.decomposeFunction(TypeRepr.of[H].dealias)
    val (unwrappedReturn, _) = returnType.dealias match {
      case AppliedType(cf, List(_, result)) if cf.typeSymbol.fullName.contains("ContextFunction") => (result, true)
      case other => (other, false)
    }
    val (errorTypeRepr, responseTypeRepr) = unwrappedReturn.dealias match {
      case AppliedType(_, List(e, r)) => (e, r)
      case _ => (TypeRepr.of[Nothing], TypeRepr.of[Nothing])
    }
    val bodyTypeRepr = responseTypeRepr.dealias match {
      case AppliedType(_, args) if args.nonEmpty => args.last
      case _ => TypeRepr.of[Nothing]
    }
    val returnsEndpoint = info.response.isEndpoint

    val paramTypes = TypeRepr.of[H].dealias match {
      case AppliedType(_, args) => args.init
      case _ => report.errorAndAbort("Cannot decompose handler type")
    }

    val isEventStream = info.response.wrapperName == "EventStream"
    val isStreamResponse = info.response.wrapperName == "StreamResponse"

    // Body-less response wrappers (NoContent, SeeOther, NotModified) carry no body type, so the
    // macro must not summon a BodyEncoder for them: there is nothing to encode.
    val hasResponseBody = info.response.bodyTypeRepr.isDefined

    // Response-side content negotiation engages when the handler declares Header[Accept] and the
    // wrapper carries a body. The media types offered are exactly those with an encoder.
    val negotiatesContent =
      !isEventStream && !isStreamResponse && hasResponseBody && info.params.exists { p =>
        p.kind == HandlerIntrospection.ParamKind.HeaderParam &&
        HandlerIntrospection.innerTypeOf(paramTypes(p.index)) =:=
          TypeRepr.of[org.ardaproject.melian.extraction.FromHeader.Accept]
      }

    val responseStatus =
      SchemaGen.responseStatusCode(info.response.wrapperName, responseTypeRepr)
    val customStatusCode = Option.when(info.response.wrapperName == "Status")(responseStatus)

    (errorTypeRepr.asType, responseTypeRepr.asType, bodyTypeRepr.asType) match {
      case ('[e], '[r], '[b]) =>
        val bodyEncoderExpr: Option[Expr[org.ardaproject.eru.http.BodyEncoder[b]]] =
          if isEventStream || isStreamResponse || !hasResponseBody || negotiatesContent then None
          else
            Some(
              summonOrAbort[org.ardaproject.eru.http.BodyEncoder[b]](
                method,
                pathStr,
                "response",
                s"BodyEncoder[${Type.show[b]}]"
              )
            )

        // Typed SSE: for an EventStream[A] whose element type is not ServerSentEvent, each event
        // is JSON-encoded via Encoder[A, JsonValue]. Element type ServerSentEvent is the raw
        // passthrough mode and needs no encoder.
        val rawSse = TypeRepr.of[b].dealias =:= TypeRepr.of[org.ardaproject.eru.http.ServerSentEvent]
        val sseEventEncoder
          : Option[Expr[org.ardaproject.sarati.codec.Encoder[b, org.ardaproject.sarati.ast.json.JsonValue]]] =
          if !isEventStream || rawSse then None
          else
            Some(
              summonOrAbort[org.ardaproject.sarati.codec.Encoder[b, org.ardaproject.sarati.ast.json.JsonValue]](
                method,
                pathStr,
                "response",
                s"Encoder[${Type.show[b]}, JsonValue] (SSE event payload)"
              )
            )

        // Negotiation needs the Sarati encoders directly: JSON is the baseline, XML and YAML are
        // opt-in via their encoders' presence.
        val negotiatedMediaTypes: Vector[String] =
          if isStreamResponse then Vector("*/*")
          else if !negotiatesContent then Vector("application/json")
          else {
            val base = Vector("application/json")
            val withXml =
              if Expr.summon[org.ardaproject.sarati.codec.Encoder[b, org.ardaproject.sarati.ast.xml.XmlNode]].isDefined
              then base :+ "application/xml"
              else base
            if Expr.summon[org.ardaproject.sarati.codec.Encoder[b, org.ardaproject.sarati.ast.yaml.YamlValue]].isDefined
            then withXml :+ "application/yaml"
            else withXml
          }

        val negotiatorExpr: Option[Expr[ResponseNegotiator[b]]] =
          if !negotiatesContent then None
          else {
            val jsonEnc =
              summonOrAbort[org.ardaproject.sarati.codec.Encoder[b, org.ardaproject.sarati.ast.json.JsonValue]](
                method,
                pathStr,
                "response",
                s"Encoder[${Type.show[b]}, JsonValue]"
              )
            val xmlEnc = Expr.summon[org.ardaproject.sarati.codec.Encoder[b, org.ardaproject.sarati.ast.xml.XmlNode]]
            val yamlEnc =
              Expr.summon[org.ardaproject.sarati.codec.Encoder[b, org.ardaproject.sarati.ast.yaml.YamlValue]]
            val xmlOpt = xmlEnc match {
              case Some(enc) => '{ Some($enc) }
              case None => '{ None }
            }
            val yamlOpt = yamlEnc match {
              case Some(enc) => '{ Some($enc) }
              case None => '{ None }
            }
            Some('{ ResponseNegotiator[b]($jsonEnc, $xmlOpt, $yamlOpt) })
          }

        // Error rendering tiers: an ErrorRenderer given in scope (endpoint tier) wins; otherwise
        // the builder-level renderer active at this registration (group/global tier), with the
        // built-in problem-details 500 as the last resort.
        val summonedErrorRenderer = Expr.summon[org.ardaproject.melian.ErrorRenderer[e]]

        val handlerExpr: Expr[HandlerFn] = '{
          // Status[Code, A] routes resolve their phantom code once, at route construction; the
          // macro validated it at compile time, so this cannot fail. Other routes carry None.
          val hoistedStatus: Option[org.ardaproject.eru.http.StatusCode] = ${
            customStatusCode match {
              case Some(code) =>
                '{ Some(org.ardaproject.eru.http.StatusCode(${ Expr(code) }).unsafeRunSync()) }
              case None => '{ None }
            }
          }
          (request: org.ardaproject.eru.http.Request[org.ardaproject.eru.http.Body], pathParams: Map[String, String]) =>
            ${
              // Build typed extractions: store Type[a] (crosses quote boundaries) not TypeRepr.
              // Path parameters draw their names from templateParamNames in order; we pre-zip the
              // path params with their template names so the per-param mapping needs no counter.
              val pathParamNames: Map[Int, String] = {
                val pathParamIndices =
                  paramTypes.zip(info.params).zipWithIndex.collect {
                    case ((_, p), i) if p.kind == HandlerIntrospection.ParamKind.PathParam => i
                  }
                pathParamIndices.zip(templateParamNames).toMap
              }
              // Single-parameter routes take a fast path: extract directly (no attempt/Result
              // wrapping), so the value stays typed, the extraction error propagates naturally,
              // and the handler call needs no asInstanceOf.
              if paramTypes.size == 1 then {
                val (tpe, paramInfo) = (paramTypes.head, info.params.head)
                val innerType = HandlerIntrospection.innerTypeOf(using q)(tpe)
                innerType.asType match {
                  case '[a] =>
                    if isDecodeResultKind(paramInfo.kind) then {
                      val extraction =
                        mkDecodeBodyExtraction[a](paramInfo, 'request, pathStr, method, paramInfo.jsonStrict)
                      '{
                        $extraction.flatMap { (result: SaratiBridge.DecodeResult[a]) =>
                          ${
                            invokeHandlerAndEncode[H, e, r, b](
                              List('{ result.value }),
                              '{ result.warnings },
                              handler,
                              builder,
                              summonedErrorRenderer,
                              bodyEncoderExpr,
                              sseEventEncoder,
                              negotiatorExpr,
                              'hoistedStatus,
                              returnsEndpoint,
                              isEventStream,
                              'request,
                              'pathParams,
                              pathStr
                            )
                          }
                        }
                      }
                    } else {
                      val extraction =
                        mkExtraction[a](paramInfo, 0, pathParamNames, 'request, 'pathParams, pathStr, method)
                      '{
                        $extraction.flatMap { (value: a) =>
                          ${
                            invokeHandlerAndEncode[H, e, r, b](
                              List('{ value }),
                              '{ List.empty[String] },
                              handler,
                              builder,
                              summonedErrorRenderer,
                              bodyEncoderExpr,
                              sseEventEncoder,
                              negotiatorExpr,
                              'hoistedStatus,
                              returnsEndpoint,
                              isEventStream,
                              'request,
                              'pathParams,
                              pathStr
                            )
                          }
                        }
                      }
                    }
                }
              } else {
                val typedExtractions: List[(Type[?], Expr[MEru[Any]])] =
                  paramTypes.zip(info.params).zipWithIndex.map { case ((tpe, paramInfo), idx) =>
                    val innerType = HandlerIntrospection.innerTypeOf(using q)(tpe)
                    innerType.asType match {
                      case '[a] =>
                        if isDecodeResultKind(paramInfo.kind) then {
                          val extraction =
                            mkDecodeBodyExtraction[a](paramInfo, 'request, pathStr, method, paramInfo.jsonStrict)
                          (Type.of[SaratiBridge.DecodeResult[a]], '{ $extraction: MEru[Any] })
                        } else {
                          val extraction =
                            mkExtraction[a](paramInfo, idx, pathParamNames, 'request, 'pathParams, pathStr, method)
                          (Type.of[a], '{ $extraction: MEru[Any] })
                        }
                    }
                  }

                buildChain(
                  typedExtractions,
                  base = { (qInner, typedArgs, warningsExpr) =>
                    invokeHandlerAndEncode[H, e, r, b](using qInner)(
                      typedArgs,
                      warningsExpr,
                      handler,
                      builder,
                      summonedErrorRenderer,
                      bodyEncoderExpr,
                      sseEventEncoder,
                      negotiatorExpr,
                      'hoistedStatus,
                      returnsEndpoint,
                      isEventStream,
                      'request,
                      'pathParams,
                      pathStr
                    )
                  },
                  Nil
                )
              }
            }
        }

        val schemaExpr = SchemaGen.operationSchema(
          pathStr,
          method,
          info,
          paramTypes,
          templateParamNames,
          responseStatus,
          bodyTypeRepr,
          isEventStream,
          Option.when(operationIdStr.nonEmpty)(operationIdStr),
          negotiatedMediaTypes,
          Option.when(summaryStr.nonEmpty)(summaryStr),
          Option.when(descriptionStr.nonEmpty)(descriptionStr),
          tagsVec
        )

        '{
          $builder.addEntry(
            RouteEntry(
              pathTemplate = ${ Expr(pathStr) },
              method = $methodExpr,
              handler = $handlerExpr,
              schema = $schemaExpr
            )
          )
        }

      case _ => report.errorAndAbort("Failed to extract error/response/body types from handler")
    }
  }

  /** Body markers whose extraction carries decode warnings. */
  private def isDecodeResultKind(kind: HandlerIntrospection.ParamKind): Boolean =
    kind == HandlerIntrospection.ParamKind.JsonBody ||
      kind == HandlerIntrospection.ParamKind.CodedBody ||
      kind == HandlerIntrospection.ParamKind.FormBody

  /** Dispatches to the body extraction builder for each body marker kind. */
  private def mkDecodeBodyExtraction[A: Type](using
    q: Quotes
  )(
    paramInfo: HandlerIntrospection.ParamInfo,
    request: Expr[org.ardaproject.eru.http.Request[org.ardaproject.eru.http.Body]],
    pathStr: String,
    method: String,
    strict: Boolean
  ): Expr[MEru[SaratiBridge.DecodeResult[A]]] = {
    import q.reflect.*
    paramInfo.kind match {
      case HandlerIntrospection.ParamKind.JsonBody => mkJsonBodyExtraction[A](request, pathStr, method, strict)
      case HandlerIntrospection.ParamKind.CodedBody => mkCodedBodyExtraction[A](request, pathStr, method, strict)
      case HandlerIntrospection.ParamKind.FormBody => mkFormBodyExtraction[A](request, pathStr, method)
      case other => report.errorAndAbort(s"Not a body marker kind: $other")
    }
  }

  /** Recursively builds e.attempt.flatMap { r => ... } chain.
    *
    * Each extraction is attempted (Eru[Nothing, Result[...]]). The flatMap never fails since
    * attempted effects always succeed. At the base case, all Result bindings are in scope and we
    * check for errors / call the handler.
    */
  private def buildChain(using
    q: Quotes
  )(
    remaining: List[(Type[?], Expr[MEru[Any]])],
    base: (Quotes, List[Expr[Any]], Expr[List[String]]) => Expr[
      MEru[org.ardaproject.eru.http.Response[org.ardaproject.eru.http.Body]]
    ],
    accumulated: List[(Type[?], Expr[org.ardaproject.eru.Result[ErrType, Any]])]
  ): Expr[MEru[org.ardaproject.eru.http.Response[org.ardaproject.eru.http.Body]]] = {

    remaining match {
      case Nil =>
        val errorExprs = accumulated.map(_._2)
        val errorList = Expr.ofList(errorExprs)

        val typedArgs: List[Expr[Any]] = accumulated.map { case (tpe, resultExpr) =>
          tpe match {
            case '[SaratiBridge.DecodeResult[inner]] =>
              '{
                val org.ardaproject.eru.Result.Success(v) = $resultExpr.runtimeChecked
                v.asInstanceOf[SaratiBridge.DecodeResult[inner]].value // scalafix:ok DisableSyntax.asInstanceOf
              }
            case '[a] =>
              // The success payload arrives type-erased as Result[ErrType, Any]
              // (line ~114 upcasts each extraction so the heterogeneous list can
              // be chained homogeneously). Its element type is `a` but the Expr's
              // pickled type is erased, so asExprOf cannot refine it; the value
              // cast that recovers `a` is the irreducible boundary, the same
              // erase-then-recover-by-carried-Type pattern as Valar's named-tuple
              // productElement access. This block is spliced only into the branch
              // where every extraction already succeeded, so the Success pattern
              // is irrefutable by construction: the runtimeChecked binding states
              // that (no throw), and a MatchError would only surface a broken invariant.
              '{
                val org.ardaproject.eru.Result.Success(v) = $resultExpr.runtimeChecked
                v.asInstanceOf[a] // scalafix:ok DisableSyntax.asInstanceOf
              }
          }
        }

        val warningExprs: List[Expr[List[String]]] = accumulated.flatMap { case (tpe, resultExpr) =>
          tpe match {
            case '[SaratiBridge.DecodeResult[inner]] =>
              List(
                '{
                  val org.ardaproject.eru.Result.Success(v) = $resultExpr.runtimeChecked
                  v.asInstanceOf[SaratiBridge.DecodeResult[inner]].warnings // scalafix:ok DisableSyntax.asInstanceOf
                }
              )
            case _ => Nil
          }
        }
        val warningsExpr: Expr[List[String]] = '{ ${ Expr.ofList(warningExprs) }.flatten }

        '{
          val errors = $errorList.collect { case org.ardaproject.eru.Result.Failure(e) => e }
          if errors.nonEmpty then {
            val requestErrors = errors.collect { case e: org.ardaproject.melian.RequestError => e }
            val httpErrors = errors.collect { case e: org.ardaproject.eru.http.HttpError => e }
            if httpErrors.nonEmpty then org.ardaproject.eru.Eru.fail(httpErrors.head: ErrType)
            else
              org.ardaproject.eru.Eru.fail(
                org.ardaproject.melian.RequestError.combine(requestErrors.toVector): ErrType
              )
          } else {
            ${ base(q, typedArgs, warningsExpr) }
          }
        }

      case (tpe, extractionExpr) :: tail =>
        '{
          $extractionExpr.attempt.flatMap { (result: org.ardaproject.eru.Result[ErrType, Any]) =>
            ${
              buildChain(
                tail,
                base,
                accumulated :+ (tpe, 'result)
              )
            }
          }
        }
    }
  }

  /** Invokes the handler with the recovered arguments and encodes/renders the result.
    *
    * `typedArgs` are `Expr[Any]` only in their list type; each element's underlying term keeps its
    * real `a` type, so `Apply` sees correctly-typed arguments. Shared by the multi-parameter base
    * case and the single-parameter fast path.
    */
  private def invokeHandlerAndEncode[H: Type, E: Type, R: Type, B: Type](using
    q: Quotes
  )(
    typedArgs: List[Expr[Any]],
    warnings: Expr[List[String]],
    handler: Expr[H],
    builder: Expr[RouterBuilder],
    summonedErrorRenderer: Option[Expr[org.ardaproject.melian.ErrorRenderer[E]]],
    bodyEncoder: Option[Expr[org.ardaproject.eru.http.BodyEncoder[B]]],
    sseEventEncoder: Option[Expr[org.ardaproject.sarati.codec.Encoder[B, org.ardaproject.sarati.ast.json.JsonValue]]],
    negotiator: Option[Expr[ResponseNegotiator[B]]],
    hoistedStatus: Expr[Option[org.ardaproject.eru.http.StatusCode]],
    returnsEndpoint: Boolean,
    isEventStream: Boolean,
    request: Expr[org.ardaproject.eru.http.Request[org.ardaproject.eru.http.Body]],
    pathParams: Expr[Map[String, String]],
    pathStr: String
  ): Expr[MEru[org.ardaproject.eru.http.Response[org.ardaproject.eru.http.Body]]] = {
    import q.reflect.*
    val pathTemplateExpr = Expr(pathStr)

    val typedCall = Apply(
      Select.unique(handler.asTerm, "apply"),
      typedArgs.map(_.asTerm)
    )

    // For Endpoint handlers the Apply produces an Endpoint[E, R] =
    // RequestContext ?=> Eru[E, R]. Rather than cast to Function1, we refine the Expr to its true
    // type and let the context function auto-apply against a given RequestContext brought into
    // scope: zero cast. Plain handlers are already Eru[E, R].
    val eruExpr: Expr[org.ardaproject.eru.Eru[E, R]] =
      if returnsEndpoint then {
        val endpointExpr = typedCall.asExprOf[org.ardaproject.melian.Endpoint[E, R]]
        '{
          val ctx: org.ardaproject.melian.RequestContext =
            LiveRequestContext.from($request, $warnings)
          $endpointExpr(using ctx)
        }
      } else typedCall.asExprOf[org.ardaproject.eru.Eru[E, R]]

    if isEventStream then
      '{
        $eruExpr.attempt.flatMap {
          case org.ardaproject.eru.Result.Success(response) =>
            ${
              sseEventEncoder match {
                case Some(enc) =>
                  '{ encodeTypedEventStream[R, B](response, $enc, $warnings) }
                case None =>
                  '{ encodeRawEventStream[R](response, $warnings) }
              }
            }
          case org.ardaproject.eru.Result.Failure(domainError) =>
            ${ renderError[E]('domainError, builder, summonedErrorRenderer) }
        }
      }
    else {
      val enc: Expr[Option[org.ardaproject.eru.http.BodyEncoder[B]]] = bodyEncoder match {
        case Some(e) => '{ Some($e) }
        case None => '{ None }
      }
      val neg: Expr[Option[ResponseNegotiator[B]]] = negotiator match {
        case Some(n) => '{ Some($n) }
        case None => '{ None }
      }

      '{
        $eruExpr.attempt.flatMap {
          case org.ardaproject.eru.Result.Success(response) =>
            encodeResponse[R, B](
              response,
              $enc,
              $neg,
              $hoistedStatus,
              $pathTemplateExpr,
              $pathParams,
              $warnings,
              $request
            )
          case org.ardaproject.eru.Result.Failure(domainError) =>
            ${ renderError[E]('domainError, builder, summonedErrorRenderer) }
        }
      }
    }
  }

  /** The failure branch of a compiled route: an `ErrorRenderer` given in scope (endpoint tier)
    * wins; otherwise the builder-level renderer active at this route's registration (group/global
    * tier); the built-in problem-details 500 is the last resort.
    */
  private def renderError[E: Type](using
    q: Quotes
  )(
    domainError: Expr[E],
    builder: Expr[RouterBuilder],
    summonedErrorRenderer: Option[Expr[org.ardaproject.melian.ErrorRenderer[E]]]
  ): Expr[org.ardaproject.eru.Eru[Nothing, org.ardaproject.eru.http.Response[org.ardaproject.eru.http.Body]]] =
    summonedErrorRenderer match {
      case Some(renderer) => '{ $renderer.render($domainError) }
      case None =>
        '{
          $builder.groupErrorRenderer match {
            case Some(r) if r.isDefinedAt($domainError) => r($domainError)
            case _ => ProblemDetails.renderDomainFallback($domainError)
          }
        }
    }

  /** Compiles a WebSocket route binding.
    *
    * The handler's marked parameters (Path/Query/Header) are extracted from the upgrade request by
    * the same Girdle machinery as HTTP routes. Its return type must be `WebSocketEndpoint[In, Out]`
    * -- a function from the typed [[org.ardaproject.melian.WebSocketSession]] to
    * `Eru[WebSocketError | HttpError, Unit]`. The route is registered under `Method.GET`; the RFC
    * 6455 upgrade itself is performed by eru-http's `WebSocketServer`.
    *
    * Inbound messages are decoded strictly via `Decoder[JsonValue, In]` and `Validator[In]`; a
    * rejected message closes the connection with 1003. Outbound messages are encoded via
    * `Encoder[Out, JsonValue]`.
    */
  def addWebSocketRoute[H: Type](
    builder: Expr[RouterBuilder],
    path: Expr[String],
    handler: Expr[H],
    wsConfig: Expr[org.ardaproject.eru.http.server.WebSocketServerConfig],
    operationId: Expr[String],
    summary: Expr[String],
    description: Expr[String],
    tags: Expr[String]
  )(using q: Quotes): Expr[RouterBuilder] = {
    import q.reflect.*

    val pathStr = path.valueOrAbort
    val operationIdStr = operationId.value.getOrElse("")
    val summaryStr = summary.value.getOrElse("")
    val descriptionStr = description.value.getOrElse("")
    val tagsVec = tags.value.getOrElse("").split(",").map(_.trim).filter(_.nonEmpty).toVector

    val template = PathTemplate.parse(pathStr) match {
      case Right(p) => p
      case Left(e) => report.errorAndAbort(s"Invalid path template: $e")
    }

    val info = HandlerIntrospection.analyze[H]
    verifyPathParams("WEBSOCKET", pathStr, template, info)
    verifySingleBodyMarker("WEBSOCKET", pathStr, info)
    // The upgrade request is a GET: body markers can never be satisfied and would only fail at
    // runtime with BodyMissing, so reject them where everything else is rejected -- compile time.
    if info.hasBody then
      report.errorAndAbort(
        MacroErrors.formatMethodConstraint(
          "WEBSOCKET",
          pathStr,
          "WebSocket upgrade requests are GETs and cannot carry a body, but the handler declares a body parameter (Json[A], Coded[A], Form[A], or BodyStream).",
          "Extract request data from path, query, and header parameters only."
        )
      )

    // The return type must be WebSocketEndpoint[In, Out] = WebSocketSession[In, Out] => Eru[...].
    val (_, returnType) = HandlerIntrospection.decomposeFunction(TypeRepr.of[H].dealias)
    val (wsFunction, isEndpoint) = returnType.dealias match {
      case AppliedType(cf, List(_, result)) if cf.typeSymbol.fullName.contains("ContextFunction") =>
        (result, true)
      case other => (other, false)
    }
    val (sessionTypeRepr, _) = HandlerIntrospection.decomposeFunction(wsFunction)
    val (inTypeRepr, outTypeRepr) = sessionTypeRepr.headOption match {
      case Some(AppliedType(base, List(inT, outT))) if base.typeSymbol.name == "WebSocketSession" =>
        (inT, outT)
      case other =>
        report.errorAndAbort(
          MacroErrors.formatMethodConstraint(
            "WEBSOCKET",
            pathStr,
            s"WebSocket handler must return WebSocketEndpoint[In, Out], got: ${other.map(_.show).getOrElse("?")}.",
            "Declare the return type as WebSocketEndpoint[ClientMessage, ServerMessage]."
          )
        )
    }

    val paramTypes = TypeRepr.of[H].dealias match {
      case AppliedType(_, args) => args.init
      case _ => report.errorAndAbort("Cannot decompose handler type")
    }
    val templateParamNames = template.paramNames

    (inTypeRepr.asType, outTypeRepr.asType) match {
      case ('[in], '[out]) =>
        val decoderExpr =
          summonOrAbort[org.ardaproject.sarati.codec.Decoder[org.ardaproject.sarati.ast.json.JsonValue, in]](
            "WEBSOCKET",
            pathStr,
            "message",
            s"Decoder[JsonValue, ${Type.show[in]}]"
          )
        val validatorExpr =
          summonOrAbort[org.ardaproject.valar.Validator[in]](
            "WEBSOCKET",
            pathStr,
            "message",
            s"Validator[${Type.show[in]}]"
          )
        val encoderExpr =
          summonOrAbort[org.ardaproject.sarati.codec.Encoder[out, org.ardaproject.sarati.ast.json.JsonValue]](
            "WEBSOCKET",
            pathStr,
            "message",
            s"Encoder[${Type.show[out]}, JsonValue]"
          )

        val pathParamNames: Map[Int, String] = {
          val pathParamIndices =
            paramTypes.zip(info.params).zipWithIndex.collect {
              case ((_, p), i) if p.kind == HandlerIntrospection.ParamKind.PathParam => i
            }
          pathParamIndices.zip(templateParamNames).toMap
        }

        val handlerExpr: Expr[HandlerFn] = '{
          (request: org.ardaproject.eru.http.Request[org.ardaproject.eru.http.Body], pathParams: Map[String, String]) =>
            ${
              val typedExtractions: List[(Type[?], Expr[MEru[Any]])] =
                paramTypes.zip(info.params).zipWithIndex.map { case ((tpe, paramInfo), idx) =>
                  val innerType = HandlerIntrospection.innerTypeOf(using q)(tpe)
                  innerType.asType match {
                    case '[a] =>
                      if isDecodeResultKind(paramInfo.kind) then {
                        val extraction = mkDecodeBodyExtraction[a](paramInfo, 'request, pathStr, "WEBSOCKET", false)
                        (Type.of[SaratiBridge.DecodeResult[a]], '{ $extraction: MEru[Any] })
                      } else {
                        val extraction =
                          mkExtraction[a](paramInfo, idx, pathParamNames, 'request, 'pathParams, pathStr, "WEBSOCKET")
                        (Type.of[a], '{ $extraction: MEru[Any] })
                      }
                  }
                }

              buildChain(
                typedExtractions,
                base = { (qInner, typedArgs, _) =>
                  buildWebSocketBase[H, in, out](using qInner)(
                    typedArgs,
                    handler,
                    isEndpoint,
                    decoderExpr,
                    validatorExpr,
                    encoderExpr,
                    wsConfig,
                    'request
                  )
                },
                Nil
              )
            }
        }

        val schemaExpr = SchemaGen.operationSchema(
          pathStr,
          "GET",
          info,
          paramTypes,
          templateParamNames,
          responseStatus = 101,
          responseBodyType = TypeRepr.of[Nothing],
          isEventStream = false,
          Option.when(operationIdStr.nonEmpty)(operationIdStr),
          Vector.empty,
          Option.when(summaryStr.nonEmpty)(summaryStr),
          Option.when(descriptionStr.nonEmpty)(descriptionStr),
          tagsVec,
          isWebSocket = true
        )

        '{
          $builder.addEntry(
            RouteEntry(
              pathTemplate = ${ Expr(pathStr) },
              method = org.ardaproject.eru.http.Method.GET,
              handler = $handlerExpr,
              schema = $schemaExpr
            )
          )
        }

      case _ => report.errorAndAbort("Failed to extract WebSocket message types")
    }
  }

  /** The base case of a WebSocket route's extraction chain: wraps the extracted arguments into the
    * typed session function and performs the upgrade dispatch.
    */
  private def buildWebSocketBase[H: Type, In: Type, Out: Type](using
    q: Quotes
  )(
    typedArgs: List[Expr[Any]],
    handler: Expr[H],
    isEndpoint: Boolean,
    decoderExpr: Expr[org.ardaproject.sarati.codec.Decoder[org.ardaproject.sarati.ast.json.JsonValue, In]],
    validatorExpr: Expr[org.ardaproject.valar.Validator[In]],
    encoderExpr: Expr[org.ardaproject.sarati.codec.Encoder[Out, org.ardaproject.sarati.ast.json.JsonValue]],
    wsConfig: Expr[org.ardaproject.eru.http.server.WebSocketServerConfig],
    request: Expr[org.ardaproject.eru.http.Request[org.ardaproject.eru.http.Body]]
  ): Expr[MEru[org.ardaproject.eru.http.Response[org.ardaproject.eru.http.Body]]] = {
    import q.reflect.*

    val typedCall = Apply(
      Select.unique(handler.asTerm, "apply"),
      typedArgs.map(_.asTerm)
    )
    val endpointExpr: Expr[org.ardaproject.melian.WebSocketEndpoint[In, Out]] =
      if isEndpoint then
        // (params) => RequestContext ?=> WebSocketSession => Eru — apply the context function with
        // a fresh RequestContext built from the upgrade request.
        '{
          val ctx: org.ardaproject.melian.RequestContext = LiveRequestContext.from($request)
          ${
            typedCall
              .asExprOf[org.ardaproject.melian.RequestContext ?=> org.ardaproject.melian.WebSocketEndpoint[In, Out]]
          }(using
            ctx
          )
        }
      else typedCall.asExprOf[org.ardaproject.melian.WebSocketEndpoint[In, Out]]

    '{
      val wsHandler: org.ardaproject.eru.http.server.WebSocketHandler = {
        (conn: org.ardaproject.eru.http.server.ServerWebSocketConnection) =>
          val session = new org.ardaproject.melian.WebSocketSession[In, Out](
            WebSocketRoutes.transportFor(conn),
            (message: org.ardaproject.eru.http.websocket.WebSocketMessage) =>
              ${ webSocketDecode[In]('message, decoderExpr, validatorExpr) },
            (out: Out) =>
              org.ardaproject.sarati.ast.json
                .formatJson($encoderExpr.encode(out), org.ardaproject.sarati.ast.json.compactFormat)
          )
          $endpointExpr(session)
      }
      WebSocketRoutes.dispatch($request, $wsConfig)(wsHandler)
    }
  }

  /** The strict inbound message pipeline: Rumil parse -> Sarati decode -> Valar validate. Any
    * failure becomes a rejection detail (the session closes with 1003).
    */
  private def webSocketDecode[In: Type](using
    q: Quotes
  )(
    message: Expr[org.ardaproject.eru.http.websocket.WebSocketMessage],
    decoderExpr: Expr[org.ardaproject.sarati.codec.Decoder[org.ardaproject.sarati.ast.json.JsonValue, In]],
    validatorExpr: Expr[org.ardaproject.valar.Validator[In]]
  ): Expr[Either[String, In]] = {
    import org.ardaproject.rumil.core.Result as RumilResult
    '{
      val text: String = $message match {
        case org.ardaproject.eru.http.websocket.WebSocketMessage.Text(value) => value
        case org.ardaproject.eru.http.websocket.WebSocketMessage.Binary(bytes) =>
          bytes.asString(org.ardaproject.eru.http.Charset.UTF8)
      }
      org.ardaproject.rumil.parsers.json.parseJson(text) match {
        case RumilResult.Success(json, _) =>
          if org.ardaproject.melian.router.DepthGuard.exceedsJson(json) then
            Left(
              s"decode failed: JSON nesting depth exceeds limit of ${org.ardaproject.melian.router.DepthGuard.MaxDepth}"
            )
          else
            $decoderExpr.decode(json) match {
              case org.ardaproject.sarati.Result.Success(value, _) =>
                $validatorExpr.validate(value) match {
                  case org.ardaproject.valar.ValidationResult.Valid(validated) => Right(validated)
                  case org.ardaproject.valar.ValidationResult.Invalid(errors) =>
                    Left(
                      "validation failed: " + errors
                        .map(e => s"${e.fieldPath.mkString(".")}: ${e.message}")
                        .mkString("; ")
                    )
                }
              case org.ardaproject.sarati.Result.Partial(_, errors, _) =>
                Left("decode failed: " + errors.map(_.toString).mkString("; "))
              case org.ardaproject.sarati.Result.Failure(errors, _) =>
                Left("decode failed: " + errors.map(_.toString).mkString("; "))
            }
        case RumilResult.Partial(_, errors, _) =>
          Left("parse failed: " + errors.map(_.toString).mkString("; "))
        case RumilResult.Failure(errors, _) =>
          Left("parse failed: " + errors.map(_.toString).mkString("; "))
      }
    }
  }

  // --- Types ---

  private type ErrType = org.ardaproject.melian.RequestError | org.ardaproject.eru.http.HttpError
  private type MEru[A] = org.ardaproject.eru.Eru[ErrType, A]
  private type HandlerFn =
    (org.ardaproject.eru.http.Request[org.ardaproject.eru.http.Body], Map[String, String]) => MEru[
      org.ardaproject.eru.http.Response[org.ardaproject.eru.http.Body]
    ]

  // --- Extraction builders ---

  private def mkExtraction[A: Type](using
    q: Quotes
  )(
    paramInfo: HandlerIntrospection.ParamInfo,
    idx: Int,
    pathParamNames: Map[Int, String],
    request: Expr[org.ardaproject.eru.http.Request[org.ardaproject.eru.http.Body]],
    pathParams: Expr[Map[String, String]],
    pathStr: String,
    method: String
  ): Expr[MEru[A]] = {
    import q.reflect.*
    paramInfo.kind match {
      case HandlerIntrospection.ParamKind.PathParam =>
        mkPathExtraction[A](pathParamNames(idx), pathParams, pathStr, method)
      case HandlerIntrospection.ParamKind.HeaderParam =>
        mkHeaderExtraction[A](request, pathStr, method)
      case HandlerIntrospection.ParamKind.QueryParam =>
        val name = paramInfo.queryParamName.getOrElse(
          report.errorAndAbort("Query parameter missing name; use Query[\"name\", Type]")
        )
        mkQueryExtraction[A](name, request, pathStr, method)
      case HandlerIntrospection.ParamKind.BodyStream =>
        '{
          val stream: org.ardaproject.melian.BodyStream =
            new org.ardaproject.melian.BodyStream($request.body, $request.trailers)
          org.ardaproject.eru.Eru.succeed(stream.asInstanceOf[A]) // scalafix:ok DisableSyntax.asInstanceOf
        }
      case other =>
        // Body markers never reach here: the route macros dispatch them through
        // mkDecodeBodyExtraction, which carries decode warnings.
        report.errorAndAbort(s"Unsupported parameter kind: $other")
    }
  }

  private def mkPathExtraction[A: Type](using
    q: Quotes
  )(
    paramName: String,
    pathParams: Expr[Map[String, String]],
    pathStr: String,
    method: String
  ): Expr[MEru[A]] = {
    val nameExpr = Expr(paramName)
    val fps = summonOrAbort[org.ardaproject.melian.extraction.FromPathSegment[A]](
      method,
      pathStr,
      paramName,
      s"FromPathSegment[${Type.show[A]}]"
    )
    '{
      $fps.parse($pathParams.getOrElse($nameExpr, ""), $nameExpr).mapError { err =>
        org.ardaproject.melian.RequestError.ExtractionFailed(Vector(err)): ErrType
      }
    }
  }

  private def mkHeaderExtraction[A: Type](using
    q: Quotes
  )(
    request: Expr[org.ardaproject.eru.http.Request[org.ardaproject.eru.http.Body]],
    pathStr: String,
    method: String
  ): Expr[MEru[A]] = {
    import q.reflect.*
    val fh = summonOrAbort[org.ardaproject.melian.extraction.FromHeader[A]](
      method,
      pathStr,
      "header",
      s"FromHeader[${Type.show[A]}]"
    )
    val isAccept =
      TypeRepr.of[A].dealias =:= TypeRepr.of[org.ardaproject.melian.extraction.FromHeader.Accept]
    '{
      val headerName = $fh.headerName
      $request.headers.getFirst(headerName) match {
        case Some(hv) =>
          $fh.parse(hv.value).mapError { err =>
            org.ardaproject.melian.RequestError.ExtractionFailed(Vector(err)): ErrType
          }
        case None =>
          ${
            if isAccept then
              '{
                $fh.parse("application/json").mapError { err =>
                  org.ardaproject.melian.RequestError.ExtractionFailed(Vector(err)): ErrType
                }
              }
            else
              '{
                org.ardaproject.eru.Eru.fail(
                  org.ardaproject.melian.RequestError.ExtractionFailed(
                    Vector(
                      org.ardaproject.melian.ExtractionError(
                        org.ardaproject.melian.ExtractionSource.Header,
                        headerName,
                        s"Missing required header: $headerName",
                        None,
                        None
                      )
                    )
                  ): ErrType
                )
              }
          }
      }
    }
  }

  private def mkJsonBodyExtraction[A: Type](using
    q: Quotes
  )(
    request: Expr[org.ardaproject.eru.http.Request[org.ardaproject.eru.http.Body]],
    pathStr: String,
    method: String,
    strict: Boolean
  ): Expr[MEru[SaratiBridge.DecodeResult[A]]] = {
    val jsonDec = summonOrAbort[org.ardaproject.sarati.codec.Decoder[org.ardaproject.sarati.ast.json.JsonValue, A]](
      method,
      pathStr,
      "body",
      s"Decoder[JsonValue, ${Type.show[A]}]"
    )
    val validator =
      summonOrAbort[org.ardaproject.valar.Validator[A]](method, pathStr, "body", s"Validator[${Type.show[A]}]")
    '{
      if $request.body.isEmpty then
        org.ardaproject.eru.Eru.fail(org.ardaproject.melian.RequestError.BodyMissing: ErrType)
      else
        org.ardaproject.melian.router.ContentTypeValidation
          .require($request.headers, List(org.ardaproject.eru.http.MediaType.applicationJson))
          .flatMap { _ =>
            SaratiBridge
              .decodeJsonBody[A]($request.body, ${ Expr(strict) })(using $jsonDec)
              .mapError { err =>
                org.ardaproject.melian.RequestError.DecodeFailed(List(err.message)): ErrType
              }
              .flatMap { result =>
                $validator.validate(result.value) match {
                  case org.ardaproject.valar.ValidationResult.Valid(value) =>
                    org.ardaproject.eru.Eru.succeed(SaratiBridge.DecodeResult(value, result.warnings))
                  case org.ardaproject.valar.ValidationResult.Invalid(errors) =>
                    org.ardaproject.eru.Eru.fail(
                      org.ardaproject.melian.RequestError.ValidationFailed(
                        errors.map { e =>
                          org.ardaproject.melian.FieldError(e.fieldPath.mkString("."), e.message, e.code)
                        }
                      ): ErrType
                    )
                }
              }
          }
    }
  }

  private def mkCodedBodyExtraction[A: Type](using
    q: Quotes
  )(
    request: Expr[org.ardaproject.eru.http.Request[org.ardaproject.eru.http.Body]],
    pathStr: String,
    method: String,
    strict: Boolean
  ): Expr[MEru[SaratiBridge.DecodeResult[A]]] = {
    val coded = summonCodedDecoder[A](method, pathStr)
    val validator =
      summonOrAbort[org.ardaproject.valar.Validator[A]](method, pathStr, "body", s"Validator[${Type.show[A]}]")
    '{
      org.ardaproject.melian.router.CodedBody
        .decode[A]($request.headers, $request.body, ${ Expr(strict) })(using $coded, $validator)
    }
  }

  /** Summons a [[org.ardaproject.melian.router.CodedDecoder]] for `A`, falling back to the three
    * individual Sarati decoders when no bundle is provided.
    */
  private def summonCodedDecoder[A: Type](using
    q: Quotes
  )(method: String, pathStr: String): Expr[org.ardaproject.melian.router.CodedDecoder[A]] = {
    Expr.summon[org.ardaproject.melian.router.CodedDecoder[A]] match {
      case Some(coded) => coded
      case None =>
        val jsonDec = summonOrAbort[org.ardaproject.sarati.codec.Decoder[org.ardaproject.sarati.ast.json.JsonValue, A]](
          method,
          pathStr,
          "body",
          s"Decoder[JsonValue, ${Type.show[A]}]"
        )
        val xmlDec = summonOrAbort[org.ardaproject.sarati.codec.Decoder[org.ardaproject.sarati.ast.xml.XmlNode, A]](
          method,
          pathStr,
          "body",
          s"Decoder[XmlNode, ${Type.show[A]}]"
        )
        val yamlDec = summonOrAbort[org.ardaproject.sarati.codec.Decoder[org.ardaproject.sarati.ast.yaml.YamlValue, A]](
          method,
          pathStr,
          "body",
          s"Decoder[YamlValue, ${Type.show[A]}]"
        )
        '{ org.ardaproject.melian.router.CodedDecoder.fromDecoders($jsonDec, $xmlDec, $yamlDec) }
    }
  }

  private def mkFormBodyExtraction[A: Type](using
    q: Quotes
  )(
    request: Expr[org.ardaproject.eru.http.Request[org.ardaproject.eru.http.Body]],
    pathStr: String,
    method: String
  ): Expr[MEru[SaratiBridge.DecodeResult[A]]] = {
    val formDecoder = summonOrAbort[org.ardaproject.melian.extraction.FormDecoder[A]](
      method,
      pathStr,
      "body",
      s"FormDecoder[${Type.show[A]}]"
    )
    val validator =
      summonOrAbort[org.ardaproject.valar.Validator[A]](method, pathStr, "body", s"Validator[${Type.show[A]}]")
    '{
      org.ardaproject.melian.router.FormBody.decode[A]($request.headers, $request.body)(using $formDecoder, $validator)
    }
  }

  private def mkQueryExtraction[A: Type](using
    q: Quotes
  )(
    paramName: String,
    request: Expr[org.ardaproject.eru.http.Request[org.ardaproject.eru.http.Body]],
    pathStr: String,
    method: String
  ): Expr[MEru[A]] = {
    val nameExpr = Expr(paramName)
    val fqp = summonOrAbort[org.ardaproject.melian.extraction.FromQueryParam[A]](
      method,
      pathStr,
      paramName,
      s"FromQueryParam[${Type.show[A]}]"
    )

    val onMissing: Expr[MEru[A]] = Type.of[A] match {
      // A missing optional query parameter is absence, not an error. The quote
      // pattern '[Option[t]] binds the element type t, but the macro typer does
      // not propagate the proof A =:= Option[t] into term-level expected types
      // (None: Option[t] fails as `Found: Option[t], Required: A`). The value
      // cast inside the emitted quote is the irreducible boundary, the same
      // category as Strongbow's ExprCompiler casts after a type-driven match.
      case '[Option[t]] =>
        '{ org.ardaproject.eru.Eru.succeed(None.asInstanceOf[A]) } // scalafix:ok DisableSyntax.asInstanceOf
      case _ =>
        '{
          org.ardaproject.eru.Eru.fail(
            org.ardaproject.melian.RequestError.ExtractionFailed(
              Vector(
                org.ardaproject.melian.ExtractionError(
                  org.ardaproject.melian.ExtractionSource.Query,
                  $nameExpr,
                  s"Missing required query parameter: ${$nameExpr}",
                  None,
                  None
                )
              )
            ): ErrType
          )
        }
    }

    '{
      val queryParams = $request.uri.query.fold(Map.empty[String, String])(QueryStringParser.parse)
      queryParams.get($nameExpr) match {
        case Some(raw) =>
          $fqp.parse(raw, $nameExpr).mapError { err =>
            org.ardaproject.melian.RequestError.ExtractionFailed(Vector(err)): ErrType
          }
        case None => $onMissing
      }
    }
  }

  // --- Response encoding ---

  /** Raw SSE: the stream's element type is `ServerSentEvent`, so events pass through verbatim. */
  private def encodeRawEventStream[R](
    response: R,
    warnings: List[String]
  ): org.ardaproject.eru.Eru[ErrType, org.ardaproject.eru.http.Response[org.ardaproject.eru.http.Body]] = {
    import org.ardaproject.eru.Eru
    import org.ardaproject.eru.http.*
    val sse: Eru[ErrType, Response[Body]] = (response: Any) match {
      case es: org.ardaproject.melian.EventStream[ServerSentEvent @unchecked] =>
        Response.sse(SseBridge.raw(es.source)).mapError { err =>
          HttpError.InvalidResponse(InvalidResponse(err.toString, "SSE headers")): ErrType
        }
      case other =>
        Eru.fail(HttpError.ProtocolError(s"Expected EventStream, got: ${other.getClass.getName}", "response"): ErrType)
    }
    sse.flatMap(attachWarnings(_, warnings))
  }

  /** Typed SSE: each event is JSON-encoded and emitted as a `ServerSentEvent.data`. */
  private def encodeTypedEventStream[R, B](
    response: R,
    eventEncoder: org.ardaproject.sarati.codec.Encoder[B, org.ardaproject.sarati.ast.json.JsonValue],
    warnings: List[String]
  ): org.ardaproject.eru.Eru[ErrType, org.ardaproject.eru.http.Response[org.ardaproject.eru.http.Body]] = {
    import org.ardaproject.eru.Eru
    import org.ardaproject.eru.http.*
    val sse: Eru[ErrType, Response[Body]] = (response: Any) match {
      case es: org.ardaproject.melian.EventStream[B @unchecked] =>
        Response.sse(SseBridge.typed(es.source, eventEncoder)).mapError { err =>
          HttpError.InvalidResponse(InvalidResponse(err.toString, "SSE headers")): ErrType
        }
      case other =>
        Eru.fail(HttpError.ProtocolError(s"Expected EventStream, got: ${other.getClass.getName}", "response"): ErrType)
    }
    sse.flatMap(attachWarnings(_, warnings))
  }

  /** Encodes the handler's response wrapper into an eru-http Response, then attaches the
    * `X-Melian-Warnings` header when the Girdle produced decode warnings.
    */
  private def encodeResponse[R, B](
    response: R,
    encoder: Option[org.ardaproject.eru.http.BodyEncoder[B]],
    negotiator: Option[ResponseNegotiator[B]],
    hoistedStatus: Option[org.ardaproject.eru.http.StatusCode],
    pathTemplate: String,
    pathParams: Map[String, String],
    warnings: List[String],
    request: org.ardaproject.eru.http.Request[org.ardaproject.eru.http.Body]
  ): org.ardaproject.eru.Eru[ErrType, org.ardaproject.eru.http.Response[org.ardaproject.eru.http.Body]] = {
    import org.ardaproject.eru.Eru
    import org.ardaproject.eru.http.*

    // The Accept header is only read on negotiating routes.
    val acceptHeader: Option[String] =
      if negotiator.isDefined then request.headers.getFirst(HeaderNames.Accept).map(_.value) else None

    // Encodes a wrapper body: through the negotiator when the route negotiates, otherwise through
    // the BodyEncoder given. The negotiated media type becomes the Content-Type header, mirroring
    // withEncodedBody's behavior on the plain path.
    def encodeBody(body: B): Eru[ErrType, Body] = negotiator match {
      case Some(n) => n.encode(body, acceptHeader)
      case None =>
        encoder.get.encode(body).mapError { err =>
          HttpError.BodyEncodeError(err): ErrType
        }
    }

    def withContentType(response: Response[Body], body: Body): Eru[ErrType, Response[Body]] =
      body.mediaType match {
        case Some(mt) =>
          response.withContentType(mt).mapError {
            case err: (HeaderName.InvalidHeaderName | HeaderValue.InvalidHeaderValue) =>
              HttpError.InvalidResponse(InvalidResponse(err.toString, "Content-Type header")): ErrType
          }
        case None => Eru.succeed(response)
      }

    val encoded: Eru[ErrType, Response[Body]] = (response: Any) match {
      case ok: org.ardaproject.melian.Ok[B @unchecked] =>
        negotiator match {
          case Some(_) =>
            encodeBody(ok.body).flatMap(body => withContentType(Response(StatusCode.Ok, Headers.empty, body), body))
          case None =>
            Response.ok(Body.Empty).withEncodedBody(ok.body)(using encoder.get).mapError {
              case err: EncodeError => HttpError.BodyEncodeError(err): ErrType
              case err: (HeaderName.InvalidHeaderName | HeaderValue.InvalidHeaderValue) =>
                HttpError.InvalidResponse(InvalidResponse(err.toString, "Content-Type header")): ErrType
            }
        }
      case _: org.ardaproject.melian.NoContent.type =>
        Eru.succeed(Response.noContent)
      case created: org.ardaproject.melian.Created[B @unchecked] =>
        encodeBody(created.body).flatMap { body =>
          val location: Eru[ErrType, Uri] = created.location match {
            case Some(uri) => Eru.succeed(uri)
            case None =>
              Uri.parse(deriveLocation(pathTemplate, pathParams)).mapError { err =>
                HttpError.InvalidUri(err): ErrType
              }
          }
          location.flatMap { uri =>
            withContentType(Response(StatusCode.Created, Headers.empty, body), body)
              .flatMap(_.withLocation(uri))
              .mapError {
                case err: (HeaderName.InvalidHeaderName | HeaderValue.InvalidHeaderValue) =>
                  HttpError.InvalidResponse(InvalidResponse(err.toString, "Location header")): ErrType
                case err: ErrType => err
              }
          }
        }
      case accepted: org.ardaproject.melian.Accepted[B @unchecked] =>
        negotiator match {
          case Some(_) =>
            encodeBody(accepted.body).flatMap(body =>
              withContentType(Response(StatusCode.Accepted, Headers.empty, body), body)
            )
          case None =>
            Response(StatusCode.Accepted, Headers.empty, Body.Empty)
              .withEncodedBody(accepted.body)(using encoder.get)
              .mapError {
                case err: EncodeError => HttpError.BodyEncodeError(err): ErrType
                case err: (HeaderName.InvalidHeaderName | HeaderValue.InvalidHeaderValue) =>
                  HttpError.InvalidResponse(InvalidResponse(err.toString, "Content-Type header")): ErrType
              }
        }
      case unauth: org.ardaproject.melian.Unauthorized[B @unchecked] =>
        encodeBody(unauth.body).flatMap { body =>
          withContentType(Response(StatusCode.Unauthorized, Headers.empty, body), body)
            .flatMap(_.setHeader(HeaderNames.WWWAuthenticate, unauth.challenge))
            .mapError {
              case err: (HeaderName.InvalidHeaderName | HeaderValue.InvalidHeaderValue) =>
                HttpError.InvalidResponse(InvalidResponse(err.toString, "WWW-Authenticate header")): ErrType
              case err: ErrType => err
            }
        }
      case tooMany: org.ardaproject.melian.TooManyRequests[B @unchecked] =>
        encodeBody(tooMany.body).flatMap { body =>
          withContentType(Response(StatusCode.TooManyRequests, Headers.empty, body), body)
            .flatMap(_.setHeader(HeaderNames.RetryAfter, retryAfterSeconds(tooMany.retryAfter)))
            .mapError {
              case err: (HeaderName.InvalidHeaderName | HeaderValue.InvalidHeaderValue) =>
                HttpError.InvalidResponse(InvalidResponse(err.toString, "Retry-After header")): ErrType
              case err: ErrType => err
            }
        }
      case custom: org.ardaproject.melian.Status[Int @unchecked, B @unchecked] =>
        // The macro validated the phantom code at compile time and resolved the StatusCode once
        // at route construction; Some is guaranteed exactly for Status routes.
        val status: StatusCode = hoistedStatus.get
        encodeBody(custom.body).flatMap(body => withContentType(Response(status, Headers.empty, body), body))
      case seeOther: org.ardaproject.melian.SeeOther =>
        Response(StatusCode.SeeOther, Headers.empty, Body.Empty)
          .withLocation(seeOther.location)
          .mapError { case err: (HeaderName.InvalidHeaderName | HeaderValue.InvalidHeaderValue) =>
            HttpError.InvalidResponse(InvalidResponse(err.toString, "Location header")): ErrType
          }
      case _: org.ardaproject.melian.NotModified.type =>
        Eru.succeed(Response(StatusCode.NotModified, Headers.empty, Body.Empty))
      case stream: org.ardaproject.melian.StreamResponse =>
        stream.trailers match {
          case None =>
            val body = Body.Stream(stream.chunks, stream.contentLength, stream.mediaType)
            withContentType(Response(StatusCode.Ok, Headers.empty, body), body)
          case Some(trailers) =>
            stream.contentLength match {
              case Some(_) =>
                Eru.fail(
                  HttpError.InvalidResponse(
                    InvalidResponse(
                      "StreamResponse trailers require contentLength = None",
                      "RFC 9112 Section 7.1.2"
                    )
                  ): ErrType
                )
              case None =>
                val body = Body.StreamWithTrailers(stream.chunks, None, stream.mediaType, trailers)
                withContentType(Response(StatusCode.Ok, Headers.empty, body), body)
            }
        }
      case _ =>
        Eru.succeed(Response(StatusCode.Ok, Headers.empty, Body.text(response.toString)))
    }

    encoded.flatMap(attachWarnings(_, warnings))
  }

  /** Attaches the warnings header; absent when there are no warnings (the clean common path). */
  private def attachWarnings(
    response: org.ardaproject.eru.http.Response[org.ardaproject.eru.http.Body],
    warnings: List[String]
  ): org.ardaproject.eru.Eru[ErrType, org.ardaproject.eru.http.Response[org.ardaproject.eru.http.Body]] = {
    import org.ardaproject.eru.Eru
    import org.ardaproject.eru.http.*
    if warnings.isEmpty then Eru.succeed(response)
    else {
      val count = warnings.size
      val value = s"$count decode warning${if count == 1 then "" else "s"}"
      response
        .setHeader(MelianHeaders.Warnings, value)
        .mapError { case err: (HeaderName.InvalidHeaderName | HeaderValue.InvalidHeaderValue) =>
          HttpError.InvalidResponse(InvalidResponse(err.toString, s"${MelianHeaders.Warnings} header")): ErrType
        }
    }
  }

  /** Retry-After carries delta-seconds; non-finite durations clamp to zero. */
  private def retryAfterSeconds(retryAfter: scala.concurrent.duration.Duration): String = {
    val seconds = if retryAfter.isFinite then retryAfter.toSeconds else 0L
    seconds.max(0L).toString
  }

  private def deriveLocation(pathTemplate: String, pathParams: Map[String, String]): String =
    PathTemplate.parse(pathTemplate) match {
      case Right(parsed) =>
        parsed.segments.map {
          case PathTemplate.Segment.Literal(v) => v
          case PathTemplate.Segment.Param(name) =>
            PathSegmentCodec.encodeSegment(pathParams.getOrElse(name, name))
        }.mkString("/", "/", "")
      case Left(_) => pathTemplate
    }

  // --- Verification ---

  private def verifyPathParams(using
    q: Quotes
  )(
    method: String,
    pathStr: String,
    template: PathTemplate.ParsedPath,
    info: HandlerIntrospection.HandlerInfo
  ): Unit = {
    import q.reflect.*
    if template.paramNames.size != info.pathParams.size then
      report.errorAndAbort(
        MacroErrors.formatPathMismatch(method, pathStr, template.paramNames, info.pathParams.map(_.innerTypeShow))
      )
  }

  private def verifySingleBodyMarker(using
    q: Quotes
  )(
    method: String,
    pathStr: String,
    info: HandlerIntrospection.HandlerInfo
  ): Unit = {
    import q.reflect.*
    if info.bodyMarkers.size > 1 then {
      val markers = info.bodyMarkers.map { p =>
        val label = p.kind match {
          case HandlerIntrospection.ParamKind.JsonBody => s"Json[${p.innerTypeShow}]"
          case HandlerIntrospection.ParamKind.CodedBody => s"Coded[${p.innerTypeShow}]"
          case HandlerIntrospection.ParamKind.FormBody => s"Form[${p.innerTypeShow}]"
          case HandlerIntrospection.ParamKind.BodyStream => "BodyStream"
          case other => other.toString
        }
        s"$label (parameter ${p.index + 1})"
      }.mkString(", ")
      report.errorAndAbort(
        MacroErrors.formatMethodConstraint(
          method,
          pathStr,
          s"more than one request-body marker was declared: $markers. At most one body marker (Json[A], Coded[A], Form[A], or BodyStream) is allowed.",
          "Keep one body marker and move other values to path, query, or header parameters."
        )
      )
    }
  }

  private def verifyMethodConstraints(using
    q: Quotes
  )(
    method: String,
    pathStr: String,
    info: HandlerIntrospection.HandlerInfo
  ): Unit = {
    import q.reflect.*
    val allowsBody = method match {
      case "GET" | "HEAD" | "DELETE" | "TRACE" => false
      case _ => true
    }
    val requiresBody = method match {
      case "POST" | "PUT" | "PATCH" | "QUERY" => true
      case _ => false
    }
    if !allowsBody && info.hasBody then
      report.errorAndAbort(
        MacroErrors.formatMethodConstraint(
          method,
          pathStr,
          s"$method does not allow a request body, but handler declares a body parameter (Json[A], Coded[A], Form[A], or BodyStream).",
          "Use POST or PUT for endpoints that accept a request body."
        )
      )
    if requiresBody && !info.hasBody then
      report.errorAndAbort(
        MacroErrors.formatMethodConstraint(
          method,
          pathStr,
          s"$method requires a request body, but handler declares no body parameter (Json[A], Coded[A], Form[A], or BodyStream).",
          "Add a Json[A] or BodyStream parameter for the request body."
        )
      )
  }

  // --- Summon helper ---

  private def summonOrAbort[T: Type](using
    q: Quotes
  )(
    method: String,
    pathStr: String,
    paramName: String,
    typeclassName: String
  ): Expr[T] =
    Expr.summon[T].getOrElse {
      import q.reflect.*
      report.errorAndAbort(
        MacroErrors.formatMissingInstances(
          method,
          pathStr,
          "handler",
          List(MacroErrors.MissingInstance(paramName, Type.show[T], typeclassName, s"given $typeclassName = ..."))
        )
      )
    }
}
