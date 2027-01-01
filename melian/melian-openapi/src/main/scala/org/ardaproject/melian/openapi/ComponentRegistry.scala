package org.ardaproject.melian.openapi

import org.ardaproject.melian.schema.*

/** Deduplicates named schemas from route metadata into a components registry.
  *
  * Walks all OperationSchema instances, collects named object schemas and named tagged unions
  * (`OneOfSchema`), and deduplicates by name. Anonymous unions carry an empty name and stay inline,
  * but their variants are still collected so the `$ref`s they render resolve. This is the only
  * runtime work; the type information was fully resolved at compile time.
  */
final case class ComponentRegistry(schemas: Map[String, TypeSchema])

object ComponentRegistry {

  val empty: ComponentRegistry = ComponentRegistry(Map.empty)

  def from(operations: Vector[OperationSchema]): ComponentRegistry = {
    val collected = scala.collection.mutable.Map[String, TypeSchema]()

    def register(name: String, schema: TypeSchema): Unit =
      collected.get(name) match {
        case Some(existing) =>
          require(
            existing == schema,
            s"Component name '$name' collides with a different schema; same-named schemas must be uniquely named"
          )
        case None => collected.put(name, schema): Unit
      }

    def collect(schema: TypeSchema): Unit = schema match {
      case obj: TypeSchema.ObjectSchema =>
        register(obj.name, obj)
        obj.fields.foreach(f => collect(f.schema))
      case oneOf: TypeSchema.OneOfSchema =>
        if oneOf.name.nonEmpty then register(oneOf.name, oneOf)
        oneOf.variants.foreach(collect)
      case TypeSchema.ArraySchema(items) => collect(items)
      case TypeSchema.OptionalSchema(inner) => collect(inner)
      case _ => ()
    }

    operations.foreach { op =>
      op.parameters.foreach(p => collect(p.schema))
      op.requestBody.foreach(collect)
      op.responseBody.foreach(collect)
      op.responseHeaders.foreach(h => collect(h.schema))
    }

    ComponentRegistry(collected.toMap)
  }
}
