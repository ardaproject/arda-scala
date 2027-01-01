package org.ardaproject.melian.server

import munit.FunSuite

import java.io.{ByteArrayOutputStream, EOFException, InputStream}
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.concurrent.TimeUnit
import javax.net.ssl.{SSLContext, SSLSocket, SSLSocketFactory, TrustManager, X509TrustManager}
import scala.collection.mutable.ListBuffer
import scala.util.Try

import org.ardaproject.eru.Eru
import org.ardaproject.eru.EruRuntime
import org.ardaproject.eru.http.*
import org.ardaproject.eru.http.server.{HttpServerConfig, Middleware, ServerAddress}
import org.ardaproject.melian.Ok
import org.ardaproject.melian.router.Router

/** Wires [[MelianServer.withAcme]] end-to-end against a pre-provisioned certificate store: the
  * provisioner's reuse path serves the stored PKCS12 without ACME traffic, the TLS server binds,
  * and the HTTP-01 challenge listener comes up alongside it. The full issuance flow is covered by
  * eru-http-acme's own integration spec; what this pins is Melian's wiring (DESIGN.md 14.1).
  */
class AcmeProvisioningSpec extends FunSuite {

  given runtime: EruRuntime = EruRuntime.shared

  override def afterAll(): Unit = {
    Try(EruRuntime.shared.cleanup()): Unit
    super.afterAll()
  }

  private val Domain = "issued.example.com"

  private val TestKeyStorePassword = "melian-acme-test-password"

  /** Pre-provisions `storePath/<domain>/<domain>.p12` + `cert.pem` with a keytool-generated
    * self-signed leaf, so the provisioner reuses it instead of talking ACME.
    */
  private def preProvision(storePath: Path): Unit = {
    val dir = storePath.resolve(Domain)
    Files.createDirectories(dir)
    val p12 = dir.resolve(s"$Domain.p12")
    val gen = ProcessBuilder(
      "keytool",
      "-genkeypair",
      "-alias",
      Domain,
      "-keyalg",
      "EC",
      "-groupname",
      "secp256r1",
      "-dname",
      s"CN=$Domain",
      "-keypass",
      TestKeyStorePassword,
      "-storepass",
      TestKeyStorePassword,
      "-storetype",
      "PKCS12",
      "-keystore",
      p12.toString,
      "-validity",
      "90"
    ).redirectErrorStream(true).start()
    val out = gen.getInputStream.readAllBytes()
    assert(gen.waitFor(60, TimeUnit.SECONDS), "keytool genkeypair did not finish")
    assertEquals(gen.exitValue(), 0, s"keytool genkeypair failed:\n${new String(out)}")

    val exportPath = dir.resolve("stub.der")
    val exp = ProcessBuilder(
      "keytool",
      "-exportcert",
      "-alias",
      Domain,
      "-keypass",
      TestKeyStorePassword,
      "-storepass",
      TestKeyStorePassword,
      "-storetype",
      "PKCS12",
      "-keystore",
      p12.toString,
      "-rfc",
      "-file",
      exportPath.toString
    ).redirectErrorStream(true).start()
    val expOut = exp.getInputStream.readAllBytes()
    assert(exp.waitFor(60, TimeUnit.SECONDS), "keytool export did not finish")
    assertEquals(exp.exitValue(), 0, s"keytool export failed:\n${new String(expOut)}")
    Files.move(exportPath, dir.resolve("cert.pem")): Unit
  }

  test("withAcme: reuse path serves TLS and the challenge listener without ACME traffic") {
    val storePath = Files.createTempDirectory("melian-acme")
    preProvision(storePath)

    // M15 (melian-closeout-decisions-2026-12-30.md; audit v2 M15): the test previously omitted
    // keyStorePassword and relied on the "changeit" default. The non-default supplied password
    // proves the settings password is forwarded to the pre-provisioned PKCS12 load.
    val settings = MelianServer.AcmeSettings(
      domain = Domain,
      contactEmail = "ops@example.com",
      staging = true,
      storePath = storePath,
      http01Port = 0,
      // Unreachable on purpose: reuse must never dial the directory.
      directoryUrl = Some("http://localhost:1/directory"),
      keyStorePassword = TestKeyStorePassword
    )

    val router = Router.builder
      .get("/healthz", () => Eru.succeed(Ok("ok")))
      .build
      .getOrElse(fail("router build failed"))

    val result = MelianServer.withAcme(settings, HttpServerConfig.localhost.withPort(0), router) { (server, handle) =>
      for {
        addr <- server.start
        _ <- Eru.effect {
          assert(addr.port > 0, "TLS server must bind")
          assert(handle.challengeAddress.port > 0, "challenge listener must bind")
          assert(Files.exists(storePath.resolve(Domain).resolve(s"$Domain.p12")))
        }
          .mapError(e => HttpError.NetworkError(e.getMessage, None))
        _ <- handle.provisioner.stop()
      } yield addr
    }

    val addr = result.unsafeRunSync()
    assert(addr.port > 0)
  }

  test("withAcme: middleware overload wraps the TLS server and serves the route") {
    // M23: melian-closeout-goal.md objective 4; melian-closeout-decisions-2026-12-30.md;
    // melian-audit-findings-v2-2026-12-30.md M23.
    val storePath = Files.createTempDirectory("melian-acme-middleware")
    preProvision(storePath)

    val settings = MelianServer.AcmeSettings(
      domain = Domain,
      contactEmail = "ops@example.com",
      staging = true,
      storePath = storePath,
      http01Port = 0,
      directoryUrl = Some("http://localhost:1/directory"),
      keyStorePassword = TestKeyStorePassword
    )

    val router = Router.builder
      .get("/healthz", () => Eru.succeed(Ok("ok")))
      .build
      .getOrElse(fail("router build failed"))

    val middleware: Middleware = handler =>
      request =>
        handler(request).flatMap { response =>
          response
            .setHeader("X-Middleware", "acme")
            .mapError(e => HttpError.InvalidResponse(InvalidResponse(e.toString, "X-Middleware header")): HttpError)
        }

    val result = MelianServer.withAcme(
      settings,
      HttpServerConfig.localhost.withPort(0),
      router,
      middleware
    ) { (server, handle) =>
      for {
        addr <- server.start
        response <- Eru
          .effect(httpsGet(addr, "/healthz"))
          .mapError(e => HttpError.NetworkError(s"test: ${e.getMessage}", Some(e)))
        _ <- Eru.effect {
          assertEquals(response.status, 200)
          assertEquals(response.header("X-Middleware"), Some("acme"))
          assertEquals(response.body, "ok")
          assert(addr.port > 0, "TLS server must bind")
          assert(handle.challengeAddress.port > 0, "challenge listener must bind")
        }
          .mapError(e => HttpError.NetworkError(s"test: ${e.getMessage}", Some(e)))
        _ <- handle.provisioner.stop()
      } yield addr
    }

    val addr = result.unsafeRunSync()
    assert(addr.port > 0)
  }

  private final case class RawResponse(
    statusLine: String,
    headers: List[(String, String)],
    body: String
  ) {
    def status: Int = statusLine.split(" ", 3)(1).toInt
    def header(name: String): Option[String] =
      headers.collectFirst { case (n, v) if n.equalsIgnoreCase(name) => v }
  }

  private def trustAllSocketFactory: SSLSocketFactory = {
    val trustAll = new X509TrustManager {
      override def checkClientTrusted(chain: Array[X509Certificate], authType: String): Unit = ()
      override def checkServerTrusted(chain: Array[X509Certificate], authType: String): Unit = ()
      override def getAcceptedIssuers: Array[X509Certificate] = Array.empty
    }
    val ctx = SSLContext.getInstance("TLS")
    // scalafix:off DisableSyntax.null
    ctx.init(null, Array[TrustManager](trustAll), new SecureRandom())
    // scalafix:on DisableSyntax.null
    ctx.getSocketFactory
  }

  private def readHeaderLine(in: InputStream): String = {
    val out = new ByteArrayOutputStream()
    var line = ""
    var reading = true
    while reading do {
      val b = in.read()
      if b < 0 then throw new EOFException("EOF while reading HTTP line")
      if b == '\n' then {
        val bytes = out.toByteArray
        val len = if bytes.nonEmpty && bytes.last == '\r' then bytes.length - 1 else bytes.length
        line = new String(bytes, 0, len, StandardCharsets.ISO_8859_1)
        reading = false
      } else out.write(b)
    }
    line
  }

  private def readResponse(in: InputStream): RawResponse = {
    val statusLine = readHeaderLine(in)
    val headers = ListBuffer.empty[(String, String)]
    var line = readHeaderLine(in)
    while line.nonEmpty do {
      val colon = line.indexOf(':')
      if colon > 0 then headers += (line.substring(0, colon).trim -> line.substring(colon + 1).trim)
      line = readHeaderLine(in)
    }
    val contentLength = headers.collectFirst {
      case (name, value) if name.equalsIgnoreCase("Content-Length") => value.toInt
    }.getOrElse(0)
    val body = new Array[Byte](contentLength)
    var read = 0
    while read < contentLength do {
      val n = in.read(body, read, contentLength - read)
      if n < 0 then throw new EOFException(s"EOF at $read of $contentLength body bytes")
      read += n
    }
    RawResponse(statusLine, headers.toList, new String(body, StandardCharsets.UTF_8))
  }

  private def httpsGet(address: ServerAddress, path: String): RawResponse = {
    val raw = new Socket(address.host, address.port)
    try {
      trustAllSocketFactory.createSocket(raw, address.host, address.port, true) match {
        case tls: SSLSocket =>
          try {
            val params = tls.getSSLParameters
            params.setApplicationProtocols(Array("http/1.1"))
            tls.setSSLParameters(params)
            tls.setSoTimeout(3000)
            tls.startHandshake()
            val request = s"GET $path HTTP/1.1\r\nHost: ${address.host}\r\nConnection: close\r\n\r\n"
            tls.getOutputStream.write(request.getBytes(StandardCharsets.US_ASCII))
            tls.getOutputStream.flush()
            readResponse(tls.getInputStream)
          } finally Try(tls.close()): Unit
        case other => fail(s"Expected SSLSocket, got ${other.getClass.getName}")
      }
    } finally Try(raw.close()): Unit
  }

  test("AcmeSettings: empty and whitespace-only keyStorePassword are rejected") {
    val storePath = Files.createTempDirectory("melian-acme-password")
    val valid = MelianServer.AcmeSettings(
      domain = Domain,
      contactEmail = "ops@example.com",
      storePath = storePath,
      keyStorePassword = TestKeyStorePassword
    )

    val empty = intercept[IllegalArgumentException] {
      MelianServer.AcmeSettings(
        domain = Domain,
        contactEmail = "ops@example.com",
        storePath = storePath,
        keyStorePassword = ""
      )
    }
    assert(empty.getMessage.contains("keyStorePassword"))

    val whitespace = intercept[IllegalArgumentException] {
      MelianServer.AcmeSettings(
        domain = Domain,
        contactEmail = "ops@example.com",
        storePath = storePath,
        keyStorePassword = "   "
      )
    }
    assert(whitespace.getMessage.contains("keyStorePassword"))

    val copied = intercept[IllegalArgumentException] {
      valid.copy(keyStorePassword = "")
    }
    assert(copied.getMessage.contains("keyStorePassword"))
  }
}
