package org.ardaproject.melian.router

import munit.FunSuite

import org.ardaproject.eru.http.MediaType

class ResponseNegotiationSpec extends FunSuite {

  private val json = MediaType.applicationJson
  private val xml = MediaType.applicationXml
  private val yaml = MediaType("application", "yaml")

  test("missing, empty, and whitespace-only Accept headers default to the first supported type") {
    assertEquals(ResponseNegotiation.select(None, List(json, xml, yaml)), Some(json))
    assertEquals(ResponseNegotiation.select(Some(""), List(json, xml, yaml)), Some(json))
    assertEquals(ResponseNegotiation.select(Some("   "), List(json, xml, yaml)), Some(json))
  }

  test("an exact q=0 range is not overridden by a wildcard range") {
    assertEquals(
      ResponseNegotiation.select(Some("application/json;q=0, */*;q=0.5"), List(json, xml, yaml)),
      Some(xml)
    )
    assertEquals(ResponseNegotiation.select(Some("application/json;q=0, */*;q=0.5"), List(json)), None)
    assertEquals(
      ResponseNegotiation.select(Some("application/json;q=0, application/*;q=0.5"), List(json, xml, yaml)),
      Some(xml)
    )
    assertEquals(ResponseNegotiation.select(Some("application/json;q=0, application/*;q=0.5"), List(json)), None)
  }

  test("a wildcard q=0 range does not exclude an exact positive range") {
    assertEquals(
      ResponseNegotiation.select(Some("*/*;q=0, application/json;q=0.8"), List(json, xml, yaml)),
      Some(json)
    )
  }

  test("quality ordering selects the highest effective quality") {
    assertEquals(
      ResponseNegotiation.select(Some("application/json;q=0.2, application/xml;q=0.9"), List(json, xml, yaml)),
      Some(xml)
    )
  }

  test("a specific range beats an equally-preferred wildcard") {
    assertEquals(
      ResponseNegotiation.select(Some("application/*, application/xml"), List(json, xml, yaml)),
      Some(xml)
    )
  }

  test("equal effective quality and specificity keep server preference order") {
    assertEquals(
      ResponseNegotiation.select(Some("application/yaml;q=0.5, application/json;q=0.5"), List(json, xml, yaml)),
      Some(json)
    )
  }

  test("a header matching no supported type returns None") {
    assertEquals(ResponseNegotiation.select(Some("text/csv"), List(json, xml, yaml)), None)
  }

  test("media-range matching is case-insensitive") {
    assertEquals(ResponseNegotiation.select(Some("Application/XML"), List(json, xml, yaml)), Some(xml))
  }

  test("equally specific ranges use the highest q-value") {
    assertEquals(
      ResponseNegotiation.select(Some("application/json;q=0, application/json;q=0.5"), List(json, xml, yaml)),
      Some(json)
    )
  }
}
