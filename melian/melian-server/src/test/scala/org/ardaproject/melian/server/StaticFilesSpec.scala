package org.ardaproject.melian.server

import munit.FunSuite

import java.nio.file.attribute.FileTime
import java.nio.file.{Files, Path}
import java.time.Instant
import java.util.Comparator

import org.ardaproject.eru.Eru
import org.ardaproject.eru.http.*

class StaticFilesSpec extends FunSuite {

  private val base: Path = Files.createTempDirectory("melian-static-base")
  private val outside: Path = Files.createTempDirectory("melian-static-outside")

  private val outsideSecret = "OUTSIDE-SECRET"

  override def afterAll(): Unit = {
    deleteTree(base)
    deleteTree(outside)
  }

  private def deleteTree(dir: Path): Unit = {
    val stream = Files.walk(dir)
    try stream.sorted(Comparator.reverseOrder()).forEach(Files.delete(_))
    finally stream.close()
  }

  private val fallback: Request[Body] => Eru[HttpError, Response[Body]] = { _ =>
    Eru.succeed(Response(StatusCode.NotFound, Headers.empty, Body.text("fallback")))
  }

  private def get(path: String, headerPairs: List[(String, String)] = Nil): Request[Body] = {
    val baseRequest = Request(Method.GET, Uri.http("localhost", path = path), Headers.empty, Body.empty)
    headerPairs
      .foldLeft[Eru[Any, Request[Body]]](Eru.succeed(baseRequest)) { case (acc, (name, value)) =>
        acc.flatMap(_.addHeader(name, value))
      }
      .unsafeRunSync()
  }

  private def bodyText(response: Response[Body]): String = response.body match {
    case Body.Text(text, _, _) => text
    case _ => ""
  }

  private def header(response: Response[Body], name: String): Option[String] =
    response.headers.getFirst(name).map(_.value)

  private def writeFile(name: String, content: String): Path = {
    val file = base.resolve(name)
    val _ = Files.writeString(file, content)
    file
  }

  test("file symlink inside base pointing outside answers 400 without the outside secret") {
    val outsideFile = outside.resolve("secret.txt")
    val _ = Files.writeString(outsideFile, outsideSecret)
    val link = base.resolve("file-link.txt")
    val _ = Files.createSymbolicLink(link, outsideFile)

    val handler = StaticFiles.middleware(StaticFiles.Config(base))(fallback)
    val response = handler(get("/file-link.txt")).unsafeRunSync()

    assertEquals(response.status, StatusCode.BadRequest)
    assert(!bodyText(response).contains(outsideSecret))
  }

  test("directory symlink inside base pointing outside answers 400 without the outside secret") {
    val outsideFile = outside.resolve("secret.txt")
    val _ = Files.writeString(outsideFile, outsideSecret)
    val link = base.resolve("dir-link")
    val _ = Files.createSymbolicLink(link, outside)

    val handler = StaticFiles.middleware(StaticFiles.Config(base))(fallback)
    val response = handler(get("/dir-link/secret.txt")).unsafeRunSync()

    assertEquals(response.status, StatusCode.BadRequest)
    assert(!bodyText(response).contains(outsideSecret))
  }

  test("internal file symlink and internal directory symlink answer 400") {
    val internalFile = writeFile("internal.txt", "inside")
    val internalFileLink = base.resolve("internal-link.txt")
    val _ = Files.createSymbolicLink(internalFileLink, internalFile)

    val internalDir = Files.createDirectory(base.resolve("internal-dir"))
    val _ = Files.writeString(internalDir.resolve("page.txt"), "inside-dir")
    val internalDirLink = base.resolve("internal-dir-link")
    val _ = Files.createSymbolicLink(internalDirLink, internalDir)

    val handler = StaticFiles.middleware(StaticFiles.Config(base))(fallback)

    assertEquals(handler(get("/internal-link.txt")).unsafeRunSync().status, StatusCode.BadRequest)
    assertEquals(handler(get("/internal-dir-link/page.txt")).unsafeRunSync().status, StatusCode.BadRequest)
  }

  test("dangling symlink inside base answers 400 instead of passing through") {
    val dangling = base.resolve("dangling.txt")
    val _ = Files.createSymbolicLink(dangling, base.resolve("missing-target.txt"))

    val handler = StaticFiles.middleware(StaticFiles.Config(base))(fallback)
    val response = handler(get("/dangling.txt")).unsafeRunSync()

    assertEquals(response.status, StatusCode.BadRequest)
  }

  test("missing file and directory path pass through to the fallback") {
    val _ = Files.createDirectory(base.resolve("directory-path"))
    val handler = StaticFiles.middleware(StaticFiles.Config(base))(fallback)

    val missing = handler(get("/missing.txt")).unsafeRunSync()
    assertEquals(missing.status, StatusCode.NotFound)
    assertEquals(bodyText(missing), "fallback")

    val directory = handler(get("/directory-path")).unsafeRunSync()
    assertEquals(directory.status, StatusCode.NotFound)
    assertEquals(bodyText(directory), "fallback")
  }

  test("size cap serves a file at the cap and answers 413 above it") {
    val _ = writeFile("sixteen.txt", "abcdefghijklmnop")
    val _ = writeFile("seventeen.txt", "abcdefghijklmnopq")

    val handler = StaticFiles.middleware(StaticFiles.Config(base, maxFileSize = 16L))(fallback)

    val atCap = handler(get("/sixteen.txt")).unsafeRunSync()
    assertEquals(atCap.status, StatusCode.Ok)
    assertEquals(bodyText(atCap), "abcdefghijklmnop")

    val overCap = handler(get("/seventeen.txt")).unsafeRunSync()
    assertEquals(overCap.status, StatusCode.ContentTooLarge)
    assertEquals(header(overCap, "Content-Type"), Some("text/plain; charset=utf-8"))
    assertEquals(bodyText(overCap), "Content Too Large")
    assert(!bodyText(overCap).contains("abcdefghijklmnop"))
  }

  test("Config validates maxFileSize and defaults to 64 MiB") {
    assertEquals(StaticFiles.Config(base).maxFileSize, 64L * 1024 * 1024)
    intercept[IllegalArgumentException](StaticFiles.Config(base, maxFileSize = 0))
    intercept[IllegalArgumentException](StaticFiles.Config(base, maxFileSize = -1))
    intercept[IllegalArgumentException](StaticFiles.Config(base, maxFileSize = Int.MaxValue.toLong + 1L))
  }

  test("middleware construction rejects a missing base directory") {
    val missingBase = base.resolve("does-not-exist")
    val error = intercept[IllegalArgumentException] {
      StaticFiles.middleware(StaticFiles.Config(missingBase))(fallback)
    }
    assert(error.getMessage.contains("baseDir"))
  }

  test("If-None-Match mismatch ignores If-Modified-Since and returns 200") {
    val file = writeFile("precedence.txt", "precedence-body")
    val handler = StaticFiles.middleware(StaticFiles.Config(base))(fallback)

    val first = handler(get("/precedence.txt")).unsafeRunSync()
    val etag = header(first, "ETag").getOrElse(fail("missing ETag"))
    val future = HttpDate.format(Files.getLastModifiedTime(file).toInstant.plusSeconds(3600))

    val response = handler(
      get(
        "/precedence.txt",
        List("If-None-Match" -> "\"does-not-match\"", "If-Modified-Since" -> future)
      )
    ).unsafeRunSync()
    assertEquals(response.status, StatusCode.Ok)
    assertEquals(bodyText(response), "precedence-body")

    val control = handler(get("/precedence.txt", List("If-None-Match" -> etag))).unsafeRunSync()
    assertEquals(control.status, StatusCode.NotModified)
  }

  test("weak If-None-Match matches the server ETag and returns 304") {
    val _ = writeFile("weak.txt", "weak-body")
    val handler = StaticFiles.middleware(StaticFiles.Config(base))(fallback)

    val first = handler(get("/weak.txt")).unsafeRunSync()
    val etag = header(first, "ETag").getOrElse(fail("missing ETag"))
    assert(!etag.startsWith("W/"), s"expected strong server ETag, got $etag")

    val response = handler(get("/weak.txt", List("If-None-Match" -> s"W/$etag"))).unsafeRunSync()
    assertEquals(response.status, StatusCode.NotModified)
  }

  test("304 responses carry the same validators as the 200 response") {
    val _ = writeFile("validators.txt", "validator-body")
    val handler = StaticFiles.middleware(StaticFiles.Config(base, cacheControl = "public, max-age=60"))(fallback)

    val ok = handler(get("/validators.txt")).unsafeRunSync()
    assertEquals(ok.status, StatusCode.Ok)
    val etag = header(ok, "ETag").getOrElse(fail("missing ETag"))

    val notModified = handler(get("/validators.txt", List("If-None-Match" -> etag))).unsafeRunSync()
    assertEquals(notModified.status, StatusCode.NotModified)
    assertEquals(header(notModified, "ETag"), header(ok, "ETag"))
    assertEquals(header(notModified, "Cache-Control"), header(ok, "Cache-Control"))
    assertEquals(header(notModified, "Last-Modified"), header(ok, "Last-Modified"))
    assertEquals(header(notModified, "Content-Type"), None)
    assertEquals(header(notModified, "Content-Length"), None)
  }

  test("sub-second mtime compares truncated Last-Modified to whole seconds") {
    val file = writeFile("subsecond.txt", "subsecond-body")
    val mtime = Instant.parse("2026-01-01T12:00:00.750Z")
    val _ = Files.setLastModifiedTime(file, FileTime.from(mtime))
    val stored = Files.getLastModifiedTime(file).toInstant
    assert(stored.getNano != 0, s"filesystem truncated mtime to $stored")

    val handler = StaticFiles.middleware(StaticFiles.Config(base))(fallback)
    val ok = handler(get("/subsecond.txt")).unsafeRunSync()
    assertEquals(ok.status, StatusCode.Ok)
    val lastModified = header(ok, "Last-Modified").getOrElse(fail("missing Last-Modified"))
    assertEquals(lastModified, HttpDate.format(mtime))

    val echoed = handler(get("/subsecond.txt", List("If-Modified-Since" -> lastModified))).unsafeRunSync()
    assertEquals(echoed.status, StatusCode.NotModified)

    val oneSecondEarlier = HttpDate.format(Instant.parse("2026-01-01T11:59:59Z"))
    val stale = handler(get("/subsecond.txt", List("If-Modified-Since" -> oneSecondEarlier))).unsafeRunSync()
    assertEquals(stale.status, StatusCode.Ok)
    assertEquals(bodyText(stale), "subsecond-body")
  }

  test("malformed If-None-Match and disabled ETag still take precedence over If-Modified-Since") {
    val file = writeFile("controls.txt", "controls-body")
    val _ = Files.setLastModifiedTime(file, FileTime.from(Instant.parse("2026-01-01T12:00:00Z")))
    val handler = StaticFiles.middleware(StaticFiles.Config(base))(fallback)

    val ok = handler(get("/controls.txt")).unsafeRunSync()
    val lastModified = header(ok, "Last-Modified").getOrElse(fail("missing Last-Modified"))

    val malformed = handler(
      get(
        "/controls.txt",
        List("If-None-Match" -> "not-an-etag", "If-Modified-Since" -> lastModified)
      )
    ).unsafeRunSync()
    assertEquals(malformed.status, StatusCode.Ok)
    assertEquals(bodyText(malformed), "controls-body")

    val noEtagHandler = StaticFiles.middleware(StaticFiles.Config(base, etag = false))(fallback)
    val noEtagOk = noEtagHandler(get("/controls.txt")).unsafeRunSync()
    assertEquals(header(noEtagOk, "ETag"), None)
    val noEtagLastModified = header(noEtagOk, "Last-Modified").getOrElse(fail("missing Last-Modified"))

    val noEtag = noEtagHandler(
      get(
        "/controls.txt",
        List("If-None-Match" -> "\"whatever\"", "If-Modified-Since" -> noEtagLastModified)
      )
    ).unsafeRunSync()
    assertEquals(noEtag.status, StatusCode.Ok)
    assertEquals(bodyText(noEtag), "controls-body")
  }
}
