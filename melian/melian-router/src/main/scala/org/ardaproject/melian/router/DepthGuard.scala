package org.ardaproject.melian.router

import org.ardaproject.sarati.ast.json.JsonValue
import org.ardaproject.sarati.ast.xml.XmlNode
import org.ardaproject.sarati.ast.yaml.YamlValue

/** Iterative nesting-depth checks shared by JSON, XML, and YAML body decoding and WebSocket inbound
  * decoding.
  *
  * Each check runs after the stack-safe Rumil parser on the parsed Sarati AST, walks with an
  * explicit heap worklist, and stops as soon as a container depth exceeds [[MaxDepth]], so host
  * stack use is constant in nesting depth and no AST `equals`, `hashCode`, or `toString` is
  * invoked. Containers count 1 for an empty container and `1 + max(child container depth)`
  * otherwise; scalars, text, attributes, comments, and processing instructions contribute 0.
  */
object DepthGuard {

  /** Maximum container nesting depth accepted in request bodies and inbound WebSocket messages.
    */
  val MaxDepth: Int = 64

  /** Returns true when `json` has a container nesting depth greater than [[MaxDepth]].
    */
  def exceedsJson(json: JsonValue): Boolean =
    exceeds(json, jsonChildren)

  /** Returns true when `node` has an element nesting depth greater than [[MaxDepth]].
    */
  def exceedsXml(node: XmlNode): Boolean =
    exceeds(node, xmlChildren)

  /** Returns true when `value` has a sequence or mapping nesting depth greater than [[MaxDepth]].
    */
  def exceedsYaml(value: YamlValue): Boolean =
    exceeds(value, yamlChildren)

  private def exceeds[A](root: A, childrenOf: A => Option[Iterator[A]]): Boolean = {
    def loop(worklist: List[(A, Int)]): Boolean = worklist match {
      case Nil => false
      case (current, depth) :: rest =>
        childrenOf(current) match {
          case Some(children) =>
            if depth > MaxDepth then true
            else loop(children.map(child => (child, depth + 1)).toList ::: rest)
          case None => loop(rest)
        }
    }
    loop(List((root, 1)))
  }

  private def jsonChildren(json: JsonValue): Option[Iterator[JsonValue]] = json match {
    case JsonValue.Array(elements) => Some(elements.iterator)
    case JsonValue.Object(fields) => Some(fields.valuesIterator)
    case _ => None
  }

  private def xmlChildren(node: XmlNode): Option[Iterator[XmlNode]] = node match {
    case XmlNode.Element(_, _, children) => Some(children.iterator)
    case _ => None
  }

  private def yamlChildren(value: YamlValue): Option[Iterator[YamlValue]] = value match {
    case YamlValue.Sequence(elements) => Some(elements.iterator)
    case YamlValue.Mapping(pairs) => Some(pairs.valuesIterator)
    case _ => None
  }
}
