package org.ardaproject.melian.router

import org.ardaproject.eru.http.Method

/** Segment-by-segment trie for O(m) path dispatch where m = number of path segments. */
object RouteTrie {

  enum LookupResult derives CanEqual {
    case NotFound
    case MethodNotAllowed(allowed: Set[Method])
    case Matched(entry: RouteEntry, pathParams: Map[String, String])
  }

  private[router] final case class BoundHandler(entry: RouteEntry, paramNames: List[String])

  private[router] final case class Node(
    literals: Map[String, Node],
    param: Option[Node],
    handlers: Map[Method, BoundHandler]
  )

  private[router] val emptyNode: Node = Node(Map.empty, None, Map.empty)

  def build(routes: Vector[RouteEntry]): Either[String, RouteTrie] = {
    routes
      .foldLeft[Either[String, Node]](Right(emptyNode)) { (acc, entry) =>
        for {
          node <- acc
          parsed <- PathTemplate.parse(entry.pathTemplate)
          updated <- insertRoute(node, parsed.segments, BoundHandler(entry, parsed.paramNames))
        } yield updated
      }
      .map(root => new RouteTrie(addHeadRoutes(root)))
  }

  /** RFC 9110 Section 9.3.2: a HEAD route is auto-derived from its GET route: identical headers and
    * status, but no body. Runs once at build time; the derived entry shares the GET handler. Body
    * stripping happens at dispatch time in [[Router]], so it covers explicit HEAD routes too.
    */
  private def addHeadRoutes(node: Node): Node = {
    val handlers =
      if node.handlers.contains(Method.GET) && !node.handlers.contains(Method.HEAD) then
        node.handlers.updated(Method.HEAD, headHandler(node.handlers(Method.GET)))
      else node.handlers
    node.copy(
      handlers = handlers,
      literals = node.literals.map { case (k, v) => k -> addHeadRoutes(v) },
      param = node.param.map(addHeadRoutes)
    )
  }

  private def headHandler(get: BoundHandler): BoundHandler =
    get.copy(entry = get.entry.copy(method = Method.HEAD, schema = get.entry.schema.copy(method = "HEAD")))

  private def insertRoute(
    node: Node,
    segments: List[PathTemplate.Segment],
    handler: BoundHandler
  ): Either[String, Node] = {
    val entry = handler.entry
    segments match {
      case Nil =>
        if node.handlers.contains(entry.method) then
          Left(s"Duplicate route: ${entry.method.value} ${entry.pathTemplate}")
        else Right(node.copy(handlers = node.handlers.updated(entry.method, handler)))

      case PathTemplate.Segment.Literal(value) :: rest =>
        val child = node.literals.getOrElse(value, emptyNode)
        insertRoute(child, rest, handler).map { updatedChild =>
          node.copy(literals = node.literals.updated(value, updatedChild))
        }

      case PathTemplate.Segment.Param(_) :: rest =>
        val child = node.param.getOrElse(emptyNode)
        insertRoute(child, rest, handler).map { updatedChild =>
          node.copy(param = Some(updatedChild))
        }
    }
  }
}

final class RouteTrie private[router] (private val root: RouteTrie.Node) {

  def lookup(path: String, method: Method): RouteTrie.LookupResult = {
    val segments = splitPath(path)
    lookupMethod(root, segments, method, Nil) match {
      case Some((handler, reversedValues)) =>
        RouteTrie.LookupResult.Matched(handler.entry, bindParams(handler.paramNames, reversedValues))
      case None =>
        val allowed = collectAllowed(root, segments)
        if allowed.isEmpty then RouteTrie.LookupResult.NotFound
        else RouteTrie.LookupResult.MethodNotAllowed(allowed)
    }
  }

  private def bindParams(names: List[String], reversedValues: List[String]): Map[String, String] =
    names.zip(reversedValues.reverse).toMap

  /** Returns the first matching handler for `method` in literal-first priority order, backtracking
    * from a literal branch to the parameter branch when the literal branch has no handler for the
    * method. Parameter values are accumulated in reverse traversal order and reversed on binding.
    */
  private def lookupMethod(
    node: RouteTrie.Node,
    segments: List[String],
    method: Method,
    reversedValues: List[String]
  ): Option[(RouteTrie.BoundHandler, List[String])] = {
    segments match {
      case Nil =>
        if node.handlers.isEmpty then None
        else node.handlers.get(method).map(handler => (handler, reversedValues))
      case seg :: rest =>
        val literal = node.literals.get(seg).flatMap(lookupMethod(_, rest, method, reversedValues))
        literal.orElse(node.param.flatMap(lookupMethod(_, rest, method, seg :: reversedValues)))
    }
  }

  /** Collects the allowed methods across every terminal node that matches the full path. */
  private def collectAllowed(node: RouteTrie.Node, segments: List[String]): Set[Method] = {
    segments match {
      case Nil =>
        if node.handlers.isEmpty then Set.empty else node.handlers.keySet
      case seg :: rest =>
        val literal = node.literals.get(seg).map(collectAllowed(_, rest)).getOrElse(Set.empty)
        val param = node.param.map(collectAllowed(_, rest)).getOrElse(Set.empty)
        literal ++ param
    }
  }

  private def splitPath(path: String): List[String] = {
    val stripped = if path.startsWith("/") then path.substring(1) else path
    if stripped.isEmpty then Nil
    else stripped.split("/").toList
  }
}
