package org.ardaproject.rumil.parsers.toml

import munit.FunSuite

import org.ardaproject.rumil.core.*
import org.ardaproject.rumil.syntax.*
import org.ardaproject.sarati.ast.toml.*

class TomlStackSafetyTests extends FunSuite {

  private val depth = 50_000

  private def singleDottedHeader(depth: Int, isArrayTable: Boolean): String = {
    val sb = new StringBuilder
    sb.append(if isArrayTable then "[[" else "[")
    var i = 0
    while i < depth do {
      if i > 0 then sb.append('.')
      sb.append('a')
      i += 1
    }
    sb.append(if isArrayTable then "]]\n" else "]\n")
    sb.toString
  }

  private def descendSingleChain(doc: TomlTable): (Int, TomlTable) = {
    var current = doc
    var levels = 0
    var walking = true
    while walking do {
      current.subtables.get("a") match {
        case Some(tables) =>
          assertEquals(tables.length, 1)
          current = tables.head
          levels += 1
        case None => walking = false
      }
    }
    (levels, current)
  }

  test("nested table header freezes at 50,000 depth") {
    val input = singleDottedHeader(depth, isArrayTable = false)
    parseToml(input) match {
      case Result.Success(doc, _) =>
        val (levels, leaf) = descendSingleChain(doc)
        assertEquals(levels, depth)
        assert(!leaf.isArrayTable)
        assert(leaf.pairs.isEmpty)
        assert(leaf.subtables.isEmpty)
      case Result.Failure(errors, _) =>
        fail(s"parse failed: $errors")
      case Result.Partial(_, errors, _) =>
        fail(s"parse partial: $errors")
    }
  }

  test("nested array-table header freezes at 50,000 depth") {
    val input = singleDottedHeader(depth, isArrayTable = true)
    parseToml(input) match {
      case Result.Success(doc, _) =>
        val (levels, leaf) = descendSingleChain(doc)
        assertEquals(levels, depth)
        assert(leaf.isArrayTable)
        assert(leaf.pairs.isEmpty)
        assert(leaf.subtables.isEmpty)
      case Result.Failure(errors, _) =>
        fail(s"parse failed: $errors")
      case Result.Partial(_, errors, _) =>
        fail(s"parse partial: $errors")
    }
  }
}
