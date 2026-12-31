package org.ardaproject.rumil.parsers.xml

import munit.FunSuite

import org.ardaproject.rumil.core.*
import org.ardaproject.rumil.syntax.*
import org.ardaproject.sarati.ast.xml.*

class XmlStackSafetyTests extends FunSuite {
  import XmlNode.*

  private val depth = 50_000

  private def entityChain(depth: Int, cyclic: Boolean): String = {
    val sb = new StringBuilder
    sb.append("<!DOCTYPE r [\n")
    var i = 0
    while i < depth do {
      val value =
        if i + 1 < depth then s"&e${i + 1};"
        else if cyclic then "&e0;"
        else "v"
      sb.append("<!ENTITY e").append(i).append(" \"").append(value).append("\">\n")
      i += 1
    }
    sb.append("]>")
    sb.toString
  }

  test("declaration-only entity chain is checked at 50,000 depth") {
    val input = entityChain(depth, cyclic = false) + "\n<r/>"
    parseXml(input) match {
      case Result.Success(doc, _) =>
        doc.root match {
          case Element(_, _, children) => assert(children.isEmpty)
          case _ => fail("expected an empty root element")
        }
      case Result.Failure(errors, _) =>
        fail(s"parse failed: $errors")
      case Result.Partial(_, errors, _) =>
        fail(s"parse partial: $errors")
    }
  }

  test("entity chain expands in content at 50,000 depth") {
    val input = entityChain(depth, cyclic = false) + "\n<r>&e0;</r>"
    parseXml(input) match {
      case Result.Success(doc, _) =>
        doc.root match {
          case Element(_, _, List(Text(content))) => assertEquals(content, "v")
          case _ => fail("expected <r> with expanded text v")
        }
      case Result.Failure(errors, _) =>
        fail(s"parse failed: $errors")
      case Result.Partial(_, errors, _) =>
        fail(s"parse partial: $errors")
    }
  }

  test("entity chain expands in attribute at 50,000 depth") {
    val input = entityChain(depth, cyclic = false) + "\n<r a=\"&e0;\"/>"
    parseXml(input) match {
      case Result.Success(doc, _) =>
        doc.root match {
          case Element(_, attributes, _) =>
            assertEquals(attributes.length, 1)
            assertEquals(attributes.head.value, "v")
          case _ => fail("expected a root element with one attribute")
        }
      case Result.Failure(errors, _) =>
        fail(s"parse failed: $errors")
      case Result.Partial(_, errors, _) =>
        fail(s"parse partial: $errors")
    }
  }

  test("circular entity chain at 50,000 depth is rejected") {
    val input = entityChain(depth, cyclic = true) + "\n<r>&e0;</r>"
    parseXml(input) match {
      case Result.Failure(errors, _) =>
        val messages = errors.collect { case ParseError.Custom(message, _) => message }
        assert(
          messages.exists(_.contains("circular entity reference")),
          s"unexpected errors: $errors"
        )
      case Result.Success(_, _) =>
        fail("expected a circular entity reference failure")
      case Result.Partial(_, errors, _) =>
        fail(s"parse partial: $errors")
    }
  }

  test("nested element content parses at 50,000 depth") {
    val sb = new StringBuilder
    var i = 0
    while i < depth do {
      sb.append("<a>")
      i += 1
    }
    sb.append('x')
    i = 0
    while i < depth do {
      sb.append("</a>")
      i += 1
    }
    parseXml(sb.toString) match {
      case Result.Success(doc, _) =>
        var current = doc.root
        var levels = 1
        var leaf: Option[String] = None
        var walking = true
        while walking do {
          current match {
            case Element(_, _, children) if children.length == 1 =>
              children.head match {
                case Element(_, _, _) =>
                  current = children.head
                  levels += 1
                case Text(content) =>
                  leaf = Some(content)
                  walking = false
                case _ => fail("expected an element or text child")
              }
            case _ => fail("expected an element with one child")
          }
        }
        assertEquals(levels, depth)
        assertEquals(leaf, Some("x"))
      case Result.Failure(errors, _) =>
        fail(s"parse failed: $errors")
      case Result.Partial(_, errors, _) =>
        fail(s"parse partial: $errors")
    }
  }
}
