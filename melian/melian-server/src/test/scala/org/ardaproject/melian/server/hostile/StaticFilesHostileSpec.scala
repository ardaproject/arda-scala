package org.ardaproject.melian.server.hostile

import java.nio.file.{Files, Path}
import java.util.Comparator
import java.util.concurrent.{Executors, TimeUnit}

import org.ardaproject.eru.http.*
import org.ardaproject.eru.http.hostile.{HostileTestBase, ResourceSnapshot}
import org.ardaproject.eru.http.server.{HttpServer, HttpServerConfig}
import org.ardaproject.eru.{Eru, EruRuntime, Result as EruResult}
import org.ardaproject.melian.server.{ProtocolTestSupport, StaticFiles}

class StaticFilesHostileSpec extends HostileTestBase {

  given runtime: EruRuntime = EruRuntime.shared

  private val base: Path = Files.createTempDirectory("melian-hostile-static-base")
  private val outside: Path = Files.createTempDirectory("melian-hostile-static-outside")
  private val outsideSecret = "OUTSIDE-SECRET-HOSTILE"
  private val regularContent = "regular-hostile-body"

  private val outsideFile: Path = {
    val file = outside.resolve("secret.txt")
    val _ = Files.writeString(file, outsideSecret)
    file
  }

  private val regularFile: Path = {
    val file = base.resolve("regular.txt")
    val _ = Files.writeString(file, regularContent)
    file
  }

  val subdir: Path = {
    val dir = Files.createDirectory(base.resolve("subdir"))
    val _ = Files.writeString(dir.resolve("nested.txt"), "nested-body")
    dir
  }

  private val internalDir: Path = {
    val dir = Files.createDirectory(base.resolve("internal-dir"))
    val _ = Files.writeString(dir.resolve("page.txt"), "inside-dir")
    dir
  }

  val fileLink: Path = {
    val link = base.resolve("file-link.txt")
    val _ = Files.createSymbolicLink(link, outsideFile)
    link
  }

  val dirLink: Path = {
    val link = base.resolve("dir-link")
    val _ = Files.createSymbolicLink(link, outside)
    link
  }

  val internalLink: Path = {
    val link = base.resolve("internal-link.txt")
    val _ = Files.createSymbolicLink(link, regularFile)
    link
  }

  val internalDirLink: Path = {
    val link = base.resolve("internal-dir-link")
    val _ = Files.createSymbolicLink(link, internalDir)
    link
  }

  val danglingLink: Path = {
    val link = base.resolve("dangling.txt")
    val _ = Files.createSymbolicLink(link, base.resolve("missing-target.txt"))
    link
  }

  val atCapFile: Path = {
    val file = base.resolve("at-cap.txt")
    val _ = Files.writeString(file, "abcdefghijklmnop")
    file
  }

  val overCapFile: Path = {
    val file = base.resolve("over-cap.txt")
    val _ = Files.writeString(file, "abcdefghijklmnopq")
    file
  }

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

  private def getRequest(path: String): Request[Body] =
    Request(Method.GET, Uri.http("localhost", path = path), Headers.empty, Body.empty)

  private def bodyText(response: Response[Body]): String = response.body match {
    case Body.Text(text, _, _) => text
    case other => fail(s"Expected Text body, got: $other"); ""
  }

  private def header(response: Response[Body], name: String): Option[String] =
    response.headers.getFirst(name).map(_.value)

  private def run(
    handler: Request[Body] => Eru[HttpError, Response[Body]],
    request: Request[Body]
  ): Response[Body] = handler(request).unsafeRunSync()

  private def getLive(address: org.ardaproject.eru.http.server.ServerAddress, path: String) =
    ProtocolTestSupport.sendHttp1(
      address,
      s"GET $path HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n"
    )

  private def assertBounds(before: ResourceSnapshot, after: ResourceSnapshot): Unit = {
    val delta = after.minus(before)
    val heapMb = delta.heapUsedBytes / (1024 * 1024)
    assert(heapMb < 50L, s"Retained heap delta ${heapMb}MB exceeded 50MB bound: $delta")
    assert(delta.threadCount <= 8, s"Thread delta exceeded bound: $delta")
    if ResourceSnapshot.fdCountSupported then
      assert(delta.openFileDescriptors <= 8L, s"FD delta exceeded bound: $delta")
  }

  test("symlink and traversal attempts answer 400 and a normal file still serves") {
    requireHostileMode()
    val handler = StaticFiles.middleware(StaticFiles.Config(base))(fallback)

    val attackPaths = List(
      "/../secret.txt",
      "/subdir/../../regular.txt",
      "/..",
      "//etc/passwd",
      "/file-link.txt",
      "/dir-link/secret.txt",
      "/internal-link.txt",
      "/internal-dir-link/page.txt",
      "/dangling.txt"
    )
    attackPaths.foreach { path =>
      val response = run(handler, getRequest(path))
      assertEquals(response.status, StatusCode.BadRequest, s"Expected 400 for $path, got ${response.status}")
      val text = bodyText(response)
      assert(!text.contains(outsideSecret), s"Outside secret leaked for $path: $text")
      assert(!text.contains(regularContent), s"Internal file content leaked for $path: $text")
    }

    val missing = run(handler, getRequest("/missing.txt"))
    assertEquals(missing.status, StatusCode.NotFound)
    assertEquals(bodyText(missing), "fallback")

    val directory = run(handler, getRequest("/subdir"))
    assertEquals(directory.status, StatusCode.NotFound)
    assertEquals(bodyText(directory), "fallback")

    val normal = run(handler, getRequest("/regular.txt"))
    assertEquals(normal.status, StatusCode.Ok)
    assertEquals(bodyText(normal), regularContent)
    assertEquals(header(normal, "Content-Type"), Some("text/plain; charset=utf-8"))
    assert(header(normal, "ETag").isDefined, s"Missing ETag: ${normal.headers}")
    assert(header(normal, "Cache-Control").isDefined, s"Missing Cache-Control: ${normal.headers}")
    assert(header(normal, "Last-Modified").isDefined, s"Missing Last-Modified: ${normal.headers}")

    val head = run(
      handler,
      Request(Method.HEAD, Uri.http("localhost", path = "/regular.txt"), Headers.empty, Body.empty)
    )
    assertEquals(head.status, StatusCode.Ok)
    assertEquals(bodyText(head), regularContent)

    val post = run(
      handler,
      Request(Method.POST, Uri.http("localhost", path = "/regular.txt"), Headers.empty, Body.empty)
    )
    assertEquals(post.status, StatusCode.NotFound)
    assertEquals(bodyText(post), "fallback")
  }

  test("concurrent live symlink and traversal workload answers 400 within ResourceSnapshot bounds") {
    requireHostileMode()
    val handler = StaticFiles.middleware(StaticFiles.Config(base))(fallback)
    val liveAttackPaths = List(
      "/../secret.txt",
      "/subdir/../../regular.txt",
      "/file-link.txt",
      "/dir-link/secret.txt",
      "/internal-link.txt",
      "/internal-dir-link/page.txt",
      "/dangling.txt"
    )

    val program = HttpServer.scoped(HttpServerConfig.localhost.withPort(0))(handler) { server =>
      for {
        address <- server.start
        _ <- Eru.defer {
          val warmup = getLive(address, "/regular.txt")
          assertEquals(warmup.status, 200)
          assertEquals(warmup.body, regularContent)
          assertEquals(warmup.header("Content-Type"), Some("text/plain; charset=utf-8"))
          assert(warmup.header("ETag").isDefined, s"Missing live ETag: ${warmup.headers}")

          val executor = Executors.newFixedThreadPool(8)
          try {
            val before = ResourceSnapshot.capture()
            val tasks = (0 until 100).map { i =>
              val path = liveAttackPaths(i % liveAttackPaths.size)
              executor.submit(() => {
                val response = getLive(address, path)
                (path, response.status, response.body)
              })
            }
            val results = tasks.map(_.get(30, TimeUnit.SECONDS))
            results.foreach { case (path, status, body) =>
              assertEquals(status, 400, s"Live 400 expected for $path, got $status")
              assert(!body.contains(outsideSecret), s"Outside secret leaked live for $path: $body")
              assert(!body.contains(regularContent), s"Internal file content leaked live for $path: $body")
            }
            val after = ResourceSnapshot.capture()
            assertBounds(before, after)
          } finally {
            executor.shutdown()
            val _ = executor.awaitTermination(30, TimeUnit.SECONDS)
          }

          val control = getLive(address, "/regular.txt")
          assertEquals(control.status, 200)
          assertEquals(control.body, regularContent)
          Eru.succeed(())
        }
      } yield ()
    }

    program.attempt.unsafeRunSync() match {
      case EruResult.Success(_) => ()
      case EruResult.Failure(error) => fail(s"Live static files workload failed: $error")
    }
  }

  test("small maxFileSize serves at the cap and answers 413 above it without file bytes") {
    requireHostileMode()
    val handler = StaticFiles.middleware(StaticFiles.Config(base, maxFileSize = 16L))(fallback)

    val atCap = run(handler, getRequest("/at-cap.txt"))
    assertEquals(atCap.status, StatusCode.Ok)
    assertEquals(bodyText(atCap), "abcdefghijklmnop")

    val overCap = run(handler, getRequest("/over-cap.txt"))
    assertEquals(overCap.status, StatusCode.ContentTooLarge)
    assertEquals(header(overCap, "Content-Type"), Some("text/plain; charset=utf-8"))
    assertEquals(bodyText(overCap), "Content Too Large")
    assert(!bodyText(overCap).contains("abcdefghijklmnopq"), s"Over-cap file bytes leaked: ${bodyText(overCap)}")
  }
}
