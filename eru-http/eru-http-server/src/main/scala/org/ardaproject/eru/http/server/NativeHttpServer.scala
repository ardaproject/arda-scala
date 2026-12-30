package org.ardaproject.eru.http.server

import jdk.net.ExtendedSocketOptions

import java.io.ByteArrayOutputStream
import java.net.InetSocketAddress
import java.nio.channels.{ReadableByteChannel, ServerSocketChannel, SocketChannel, WritableByteChannel}
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.SSLContext
import scala.concurrent.duration.*

import org.ardaproject.eru.*
import org.ardaproject.eru.http.*
import org.ardaproject.eru.http.h2.{H2Error, H2Frame, H2ServerConnection, H2Settings}
import org.ardaproject.eru.prelude.*

/** Native HTTP server implementation using blocking NIO + Virtual Threads.
  *
  *   - Each connection runs on its own Virtual Thread via .fork
  *   - Blocking I/O parks the virtual thread cheaply; thread stacks grow on demand instead of
  *     reserving a fixed large stack per connection (JEP 444)
  *   - Structured concurrency ensures automatic cleanup
  *   - Simple blocking code with no event loops or callbacks
  *
  * SO_REUSEPORT Support (Linux 3.9+):
  *   - Multiple acceptor threads for multi-core scaling
  *   - Kernel-level load balancing across acceptors
  *   - Each acceptor has its own blocking ServerSocketChannel on a Virtual Thread
  *   - Enabled automatically when acceptorThreads > 1
  */
private[server] final class NativeHttpServer(
  config: HttpServerConfig,
  handler: RequestHandler,
  serverSockets: List[ServerSocketChannel],
  sslContext: Option[SSLContext],
  connectionSemaphore: Semaphore,
  writeBufferPool: ObjectPool[java.nio.ByteBuffer],
  perIpGovernor: Option[PerIpGovernor]
)(using runtime: EruRuntime)
    extends HttpServer {

  /** Track the resolved client IP for each in-flight connection. Used to:
    *   1. Call releaseConnection on handler exit (so the per-IP counter decrements).
    *   2. Enforce request-rate limits in runRequestLoop.
    * Cleared in handleClient's cleanup finalizer.
    */
  /** Resolved connection-level client address per accepted socket, tracked for request decoration
    * (`Request.clientAddress`) and for per-IP governance. The address is the TCP peer, or the
    * address a PROXY v2 preamble carried (then `fromProxy` is true). Entries live exactly as long
    * as the connection (removed in `handleClient`'s cleanup).
    */
  private val clientIps =
    new java.util.concurrent.ConcurrentHashMap[SocketChannel, (java.net.InetAddress, Boolean)]()

  /** Replay buffer: bytes the PROXY-detection path peeked off the wire that belong to the HTTP
    * stream (i.e. when the preamble signature didn't match in Optional mode). The request loop's
    * BufferedSocketReader is seeded with these bytes so HTTP parsing sees them. Cleared on read.
    */
  private val replayBytes = new java.util.concurrent.ConcurrentHashMap[SocketChannel, Array[Byte]]()

  private val running = new AtomicBoolean(true)
  private val activeClients = new java.util.concurrent.ConcurrentHashMap[SocketChannel, java.lang.Boolean]()

  /** Bounded input drain after a peer GOAWAY, before the socket is closed.
    *
    * The drain lets queued peer frames, including a PING sent immediately after GOAWAY, leave the
    * kernel buffer so closing does not send RST. The deadline keeps a hostile peer from holding the
    * connection open during close.
    */
  private val h2GoawayDrain: FiniteDuration = 250.millis

  /** Per-server FiberTracker for handler fibers. `shutdown` drains this queue, interrupting each
    * live handler and awaiting its cleanup so that resources (sockets, write-buffer permits,
    * semaphore permits) are actually released before shutdown returns — rather than lingering as
    * in-flight daemon VTs.
    */
  private val handlerTracker = FiberTracker()

  /** Bind all server sockets and start the server's accept loops.
    *
    * One accept loop runs per server socket (SO_REUSEPORT multi-threading); each loop runs as a
    * daemon fiber on its own Virtual Thread. If `watchdogInterval` is configured, the systemd
    * watchdog fiber is started here, after `Watchdog.ready()` has been signaled (see
    * `watchdogLoop`). The address is taken from the first socket (all are bound to the same port).
    */
  def start: Eru[HttpError, ServerAddress] = for {
    _ <- Eru.effect {
      serverSockets.foreach { socket =>
        socket.configureBlocking(true)
        socket.bind(new InetSocketAddress(config.host, config.port), config.backlog)
      }
    }.mapError(e => HttpError.NetworkError(s"Failed to bind server: ${e.getMessage}", Some(e)))

    address <- Eru.effect {
      serverSockets.head.getLocalAddress match {
        case addr: InetSocketAddress =>
          ServerAddress(addr.getHostString, addr.getPort)
        case other =>
          throw new IllegalStateException(s"Unexpected address type: ${other.getClass}")
      }
    }.mapError(e => HttpError.NetworkError(s"Failed to get address: ${e.getMessage}", Some(e)))

    _ <- serverSockets.foldLeft[Eru[Nothing, Unit]](Eru.unit) { (acc, socket) =>
      val forkAccept = config.serverObserver match {
        case Some(obs) => runtime.forkWithObserver(acceptLoop(socket), obs)
        case None => runtime.forkDaemon(acceptLoop(socket))
      }
      acc.flatMap(_ => forkAccept.map(_ => ()))
    }

    _ <- config.watchdogInterval match {
      case Some(interval) =>
        if !Watchdog.isAvailable then
          Eru.fail(
            HttpError.NetworkError(
              "watchdog requested (watchdogInterval is set) but the JDK does not " +
                "support Unix datagram channels. Install a JDK that includes the " +
                "standard channel provider for java.net.UnixDomainSocketAddress " +
                "(JDK 16+). When not running under systemd, do not set watchdogInterval.",
              None
            )
          )
        else
          for {
            _ <- Watchdog
              .ready()
              .mapError(t => HttpError.NetworkError(s"watchdog ready failed: ${t.getMessage}", Some(t)))
            _ <- config.serverObserver match {
              case Some(obs) => runtime.forkWithObserver(watchdogLoop(interval), obs)
              case None => runtime.forkDaemon(watchdogLoop(interval))
            }
            _ <- Eru.succeed(())
          } yield ()
      case None =>
        Eru.unit
    }

  } yield address

  /** Accept loop - blocking accept on Virtual Thread.
    *
    * Uses blocking ServerSocketChannel.accept() which is efficient on Virtual Threads (no pinning).
    * Each accepted connection is dispatched to its own daemon fiber for handling.
    *
    * With SO_REUSEPORT (acceptorThreads > 1), multiple instances of this loop run concurrently,
    * each with its own ServerSocketChannel bound to the same port. The kernel distributes incoming
    * connections across acceptors for multi-core scaling.
    *
    * Shutdown: serverSocket.close() causes accept() to throw ClosedChannelException, cleanly
    * terminating the loop.
    *
    * @param serverSocket
    *   The server socket for this accept loop (unique per acceptor thread)
    */
  private def acceptLoop(serverSocket: ServerSocketChannel): Eru[HttpError, Nothing] = {
    // One accept-loop iteration, with every transient failure contained: a failed accept (EMFILE
    // under flood), a failed socket config, or a failed fork must never kill the acceptor — the
    // server is under the most pressure exactly when these fire. Eru.forever stops on failure, so
    // the iteration catches transient errors itself, closes any socket it owns, releases what it
    // acquired, and backs off briefly before accepting again. One failure stays terminal: when
    // shutdown closes the server socket, accept() failing IS the shutdown signal, and the loop
    // must end so the fiber completes and observers see it.
    val iteration: Eru[HttpError, Unit] = (for {
      accepted <- Eru.effect(serverSocket.accept()).attempt
      _ <- accepted match {
        case Result.Failure(acceptError) if !serverSocket.isOpen =>
          Eru.fail(
            HttpError.NetworkError(s"accept: server socket closed (shutdown): ${describeError(acceptError)}", None)
          )
        case Result.Failure(acceptError) =>
          acceptFailureBackoff(s"accept failed: ${describeError(acceptError)}")
        case Result.Success(clientSocket) =>
          handleAccepted(clientSocket).attempt.flatMap {
            case Result.Success(_) => Eru.succeed(())
            case Result.Failure(e) =>
              // Whatever failed after accept (socket config on a peer that vanished, fork
              // failure), the socket is ours to close and the loop must go on. Permits and
              // governor counters are released by handleAccepted's own error path.
              acceptFailureBackoff(s"connection setup failed: ${describeError(e)}").flatMap { _ =>
                closeQuietly(clientSocket)
              }
          }
      }
    } yield ())
    Eru.forever(iteration)
  }

  /** Gate + permit + dispatch for one accepted socket. On any failure the caller closes the socket;
    * this method owns releasing everything it acquired before that point.
    */
  private def handleAccepted(clientSocket: SocketChannel): Eru[HttpError, Unit] =
    for {
      gateResult <- gateWithBound(clientSocket)
      _ <- gateResult match {
        case ConnectionGate.Rejected =>
          closeQuietly(clientSocket)
        case ConnectionGate.Accepted(address, fromProxy, trackedIp) =>
          for {
            _ <- connectionSemaphore.acquire.eru
              .mapError(e => HttpError.NetworkError(s"Failed to acquire connection permit: $e", None))
            _ <- (for {
              _ <- Eru.effect {
                clientSocket.configureBlocking(true)
                clientSocket.setOption(java.net.StandardSocketOptions.TCP_NODELAY, java.lang.Boolean.TRUE)
                try {
                  clientSocket.setOption(ExtendedSocketOptions.TCP_QUICKACK, true)
                } catch {
                  case _: Exception => ()
                }
                activeClients.put(clientSocket, java.lang.Boolean.TRUE)
                address.foreach(a => clientIps.put(clientSocket, (a, fromProxy)))
              }.mapError(e => HttpError.NetworkError(s"Socket config error: ${e.getMessage}", Some(e)))
              _ <- runtime
                .forkTracked(
                  handleClient(clientSocket).ensure(
                    connectionSemaphore.release.eru.attempt.map { _ =>
                      trackedIp.foreach { ip => perIpGovernor.foreach(_.releaseConnection(ip)) }
                    }
                  ),
                  handlerTracker
                )
                .map(_ => ())
            } yield ()).tapError { _ =>
              // The forked handler owns the permit and governor counter only once forkTracked
              // succeeds; if anything before that failed, this effect releases them.
              connectionSemaphore.release.eru.attempt.flatMap { _ =>
                trackedIp.foreach { ip => perIpGovernor.foreach(_.releaseConnection(ip)) }
                Eru.unit
              }
            }
          } yield ()
      }
    } yield ()

  /** Brief pause after a failed accept-loop iteration so a persistently failing resource (fd
    * exhaustion) does not busy-spin the acceptor.
    */
  private def acceptFailureBackoff(message: String): Eru[Nothing, Unit] =
    Eru.effect {
      System.err.println(s"[eru-http] $message")
    }.attempt
      .flatMap(_ => runtime.sleep(java.time.Duration.ofMillis(100)))
      .attempt
      .map(_ => ())

  private def closeQuietly(socket: SocketChannel): Eru[Nothing, Unit] =
    Eru.effect {
      try socket.close()
      catch { case _: Exception => () }
    }.attempt.map(_ => ())

  private def describeError(e: HttpError | Throwable): String = e match {
    case h: HttpError => h.message
    case t: Throwable => Option(t.getMessage).getOrElse(t.getClass.getSimpleName)
  }

  /** Watchdog heartbeat loop for systemd `WatchdogSec=` integration.
    *
    * Sends `WATCHDOG=1` at half the configured interval. Runs as a daemon fiber independent of
    * request handlers — a stuck handler cannot block the heartbeat. Sends `READY=1` once at startup
    * (via `Watchdog.ready()` in `start`). Stops when the `running` flag is set to false.
    */
  private def watchdogLoop(interval: scala.concurrent.duration.Duration): Eru[HttpError, Nothing] = {
    val sleepMs = interval.toMillis / 2
    val step = for {
      _ <- Watchdog.heartbeat().mapError(t => HttpError.NetworkError(s"watchdog heartbeat: ${t.getMessage}", Some(t)))
      _ <- runtime.sleep(java.time.Duration.ofMillis(sleepMs))
    } yield ()
    Eru.forever(step)
  }

  /** Decision from the connection gate (PROXY parse + per-IP governance).
    *
    *   - `Accepted(Some(ip))`: connection allowed and we tracked `ip`'s connection counter (must be
    *     released on handler exit).
    *   - `Accepted(None)`: governance disabled; no counter to decrement.
    *   - `Rejected`: caller closes the socket, no further work: the connection is closed with no
    *     HTTP response (writing a "429 too many" byte stream takes longer than the attacker spends
    *     opening the next socket) and no diagnostic info about which cap was hit.
    */
  private sealed trait ConnectionGate
  private object ConnectionGate {

    /** Connection allowed. `address` is the resolved client address (TCP peer, or PROXY-derived —
      * it is carried even when governance is off, so `Request.clientAddress` always has it);
      * `fromProxy` records whether a PROXY v2 preamble supplied it; `tracked` is the governor's key
      * when per-IP governance admitted the connection (released on handler exit).
      */
    final case class Accepted(
      address: Option[java.net.InetAddress],
      fromProxy: Boolean,
      tracked: Option[IpKey]
    ) extends ConnectionGate
    case object Rejected extends ConnectionGate
  }

  /** Apply PROXY protocol parsing + per-IP governance to a freshly-accepted socket.
    *
    * Always runs on the accept-loop VT, BEFORE any connection-semaphore permit is acquired, so a
    * rejected connection holds no resource beyond the TCP socket, which the caller closes
    * immediately. Returns synchronously; the caller decides whether to dispatch a handler or close.
    *
    * PROXY v2 parsing runs on the RAW socket for both plain and TLS connections: a PROXY-emitting
    * LB sends the preamble before any TLS handshake bytes, so at gate time the raw stream starts
    * with the preamble. After the preamble is consumed the TLS handshake proceeds normally (the
    * client does not wait for the server). With TLS + Optional mode, a non-PROXY peer's first 12
    * bytes are the start of the ClientHello — they are stashed in `replayBytes` and handed to
    * `wrapWithTLS` as pre-read seed bytes so the handshake sees the stream untouched. With TLS +
    * Required mode, a peer whose bytes are not a PROXY preamble is rejected.
    *
    * In Optional mode (plain HTTP), a non-PROXY first-12-bytes peek means the bytes are HTTP — they
    * are stashed in `replayBytes` so the downstream BufferedSocketReader can seed its buffer and
    * HTTP parsing sees the complete request.
    *
    * A `proxyRejected` flag force-rejects the connection independent of per-IP governance —
    * otherwise a mode=Required deployment with governance off would silently accept plain HTTP,
    * which is exactly what Required is supposed to forbid.
    */
  private def gateConnection(socket: SocketChannel): Eru[HttpError, ConnectionGate] =
    Eru.effect {
      var proxyRejected = false
      var fromProxy = false
      val clientAddr: Option[java.net.InetAddress] =
        if config.proxyProtocolMode == ProxyProtocolMode.Off then tcpPeerAddress(socket)
        else {
          val in = socket.socket().getInputStream
          val result = ProxyProtocol.parse(Array.empty, in)
          result match {
            case ProxyProtocol.ParseResult.Parsed(header, _) =>
              fromProxy = header.clientAddr.isDefined
              header.clientAddr.orElse(tcpPeerAddress(socket))
            case ProxyProtocol.ParseResult.NotProxyProtocol(peeked) =>
              if config.proxyProtocolMode == ProxyProtocolMode.Required then {
                proxyRejected = true
                None
              } else {
                replayBytes.put(socket, peeked): Unit
                tcpPeerAddress(socket)
              }
            case ProxyProtocol.ParseResult.Invalid(_) =>
              proxyRejected = true
              None
          }
        }

      val gateDecision: ConnectionGate =
        if proxyRejected then ConnectionGate.Rejected
        else if !config.perIpGovernanceEnabled then ConnectionGate.Accepted(clientAddr, fromProxy, None)
        else
          perIpGovernor match {
            case None => ConnectionGate.Accepted(clientAddr, fromProxy, None)
            case Some(governor) =>
              clientAddr match {
                case None =>
                  ConnectionGate.Rejected
                case Some(addr) =>
                  val ip = IpKey.fromInetAddress(addr)
                  governor.tryAcquireConnection(ip) match {
                    case PerIpGovernor.AcquireResult.Ok =>
                      ConnectionGate.Accepted(clientAddr, fromProxy, Some(ip))
                    case _ =>
                      ConnectionGate.Rejected
                  }
              }
          }

      gateDecision
    }.mapError(e => HttpError.NetworkError(s"Connection gate error: ${e.getMessage}", Some(e)))

  /** Runs the connection gate with the PROXY preamble read bounded by `proxyHandshakeTimeout`.
    *
    * The preamble read is the one blocking read on the accept-loop virtual thread; without a bound
    * a peer that stalls mid-preamble parks the acceptor forever (with one acceptor that is the
    * whole server). The gate runs under Eru `.timeout` — the same fork-and-interrupt mechanism as
    * the TLS handshake — and any failure (timeout, malformed preamble, or the interrupt closing the
    * socket) becomes `Rejected`, so the accept loop closes the socket and moves on. `Off` mode
    * skips the bound: no preamble bytes are read at all.
    */
  private def gateWithBound(socket: SocketChannel): Eru[HttpError, ConnectionGate] = {
    val gated = gateConnection(socket)
    if config.proxyProtocolMode == ProxyProtocolMode.Off then gated
    else
      gated
        .timeout(java.time.Duration.ofMillis(config.proxyHandshakeTimeout.toMillis))
        .attempt
        .flatMap {
          case Result.Success(gate) => Eru.succeed(gate)
          case Result.Failure(error) =>
            val logger = System.getLogger("org.ardaproject.eru.http.server.NativeHttpServer")
            val detail = error match {
              case throwable: Throwable =>
                s"${throwable.getClass.getName}: ${Option(throwable.getMessage).getOrElse(throwable.getClass.getSimpleName)}"
              case httpError: HttpError =>
                s"${httpError.getClass.getSimpleName}: ${httpError.message}"
            }
            logger.log(System.Logger.Level.WARNING, s"Connection gate failed: $detail")
            val throwable = error match {
              case t: Throwable => t
              case httpError: HttpError => httpError.toException
            }
            logger.log(System.Logger.Level.DEBUG, "Connection gate failure detail", throwable)
            Eru.effect {
              try socket.close()
              catch { case _: Exception => () }
            }.map(_ => ConnectionGate.Rejected: ConnectionGate)
        }
        .mapError(e => HttpError.NetworkError(s"Connection gate error: ${e.getMessage}", None))
  }

  /** Interim `100 Continue` hook (RFC 9110 Section 10.1.1): when the client declares
    * `Expect: 100-continue` on a request that declares a body, the interim response is written
    * before the body read blocks — clients like curl withhold the body until they see it. Other
    * Expect values are ignored and the request proceeds normally (RFC 9110 permits that in place of
    * 417).
    */
  private def continueIfExpected(
    channel: ReadableByteChannel & WritableByteChannel,
    writeBuffer: java.nio.ByteBuffer
  ): Headers => Eru[HttpError, Unit] = headers => {
    val expectsContinue = headers
      .getFirst(HeaderNames.Expect)
      .exists(_.value.trim.equalsIgnoreCase("100-continue"))
    val declaresBody = headers.getFirst(HeaderNames.TransferEncoding).isDefined ||
      headers.getFirst(HeaderNames.ContentLength).exists(h => h.value.trim.toLongOption.exists(_ > 0))
    if expectsContinue && declaresBody then
      HttpWriter.writeResponseWithBuffer(
        channel,
        Response(StatusCode.Continue, Headers.empty, Body.Empty),
        writeBuffer,
        config.responseWriteTimeout
      )
    else Eru.unit
  }

  private def tcpPeerAddress(socket: SocketChannel): Option[java.net.InetAddress] = {
    try
      socket.getRemoteAddress match {
        case isa: InetSocketAddress => Option(isa.getAddress)
        case _ => None
      }
    catch { case _: Exception => None }
  }

  /** Routing result for a plaintext connection after HTTP/2 preface detection. */
  private enum PlaintextRoute {
    case Http1(seed: Array[Byte])
    case H2c(preface: Array[Byte])
    case Reject(error: HttpError)
    case Close
  }

  /** Length of the reserved HTTP/2 connection-preface request-line prefix `PRI * HTTP/2.0\r\n`. A
    * mismatch at or after this offset is a malformed preface; an earlier mismatch is an ordinary
    * HTTP/1.1 request (including an extension method such as `PRI`).
    */
  private val prefaceRequestLineLength: Int = 16

  /** Classify a plaintext connection as h2c or HTTP/1.1 without read-ahead.
    *
    * Compares the gate's replay seed against the 24-byte client connection preface, then reads any
    * remaining prefix bytes one at a time from the socket with `SO_TIMEOUT` set from
    * `readHeaderTimeout` (when positive). Reading one byte at a time guarantees the accumulated
    * array is either the complete preface with no extra bytes or the exact prefix through the first
    * mismatch byte for HTTP/1.1 replay. Returns the complete preface for h2c, the accumulated bytes
    * for HTTP/1.1, a rejection error for malformed/disabled/timeout cases, or `Close` for EOF in
    * the matching-prefix state.
    */
  private def classifyPlaintextConnection(
    socket: SocketChannel,
    seed: Array[Byte],
    enableHttp2: Boolean
  ): Eru[HttpError, PlaintextRoute] =
    Eru.effect {
      val preface = H2Frame.ConnectionPreface
      val out = new ByteArrayOutputStream()
      out.write(seed)

      def routeForMismatch(mismatchAt: Int, bytes: Array[Byte]): PlaintextRoute =
        if mismatchAt < prefaceRequestLineLength then PlaintextRoute.Http1(bytes)
        else
          PlaintextRoute.Reject(
            HttpError.InvalidRequest(
              InvalidRequest("Malformed HTTP/2 connection preface", "RFC 9113 Section 3.4")
            )
          )

      def routeForFullPreface(bytes: Array[Byte]): PlaintextRoute =
        if enableHttp2 then PlaintextRoute.H2c(bytes)
        else
          PlaintextRoute.Reject(
            HttpError.InvalidRequest(
              InvalidRequest(
                "HTTP/2 connection preface received with HTTP/2 disabled",
                "RFC 9113 Section 3.4"
              )
            )
          )

      val seedLimit = math.min(seed.length, preface.length)
      var matched = 0
      var mismatchAt = -1
      while matched < seedLimit && seed(matched) == preface(matched) do matched += 1
      if matched < seedLimit then mismatchAt = matched
      else if seed.length > preface.length then mismatchAt = preface.length

      if mismatchAt >= 0 then routeForMismatch(mismatchAt, out.toByteArray)
      else if matched == preface.length then routeForFullPreface(out.toByteArray)
      else {
        val rawSocket = socket.socket()
        if config.readHeaderTimeout.isFinite && config.readHeaderTimeout > Duration.Zero then
          rawSocket.setSoTimeout(config.readHeaderTimeout.toMillis.toInt)
        val input = rawSocket.getInputStream
        var route: Option[PlaintextRoute] = None
        while route.isEmpty do {
          try {
            val next = input.read()
            if next < 0 then route = Some(PlaintextRoute.Close)
            else {
              out.write(next)
              if next.toByte != preface(matched) then route = Some(routeForMismatch(matched, out.toByteArray))
              else {
                matched += 1
                if matched == preface.length then route = Some(routeForFullPreface(out.toByteArray))
              }
            }
          } catch {
            case _: java.net.SocketTimeoutException =>
              route = Some(
                PlaintextRoute.Reject(
                  HttpError.TimeoutError(s"HTTP/2 connection preface timeout after ${config.readHeaderTimeout}")
                )
              )
          }
        }
        route.get
      }
    }.mapError { error =>
      HttpError.NetworkError(
        s"Plaintext protocol detection failed: ${Option(error.getMessage).getOrElse(error.getClass.getSimpleName)}",
        Some(error)
      )
    }

  /** Handle a single client connection.
    *
    * This runs on its own Virtual Thread, so blocking I/O is efficient. The entire request-response
    * cycle is a simple for-comprehension!
    *
    * `.ensure` runs cleanup on success, failure, AND interruption: the Eru interpreter's Effect
    * case catches InterruptedException and re-throws as InterruptedWithFinalizers preserving the
    * finalizer list, so socket cleanup is guaranteed even if the fiber is interrupted during a
    * blocking read.
    *
    * HTTP/2 is reachable two ways: TLS + ALPN negotiation keeps its existing path, and a plaintext
    * connection whose preface matches the 24-byte client connection preface is routed as
    * prior-knowledge h2c when `config.enableHttp2` is true. Plaintext connections that do not match
    * stay on the HTTP/1.1 path with any detected prefix replayed into the request reader.
    */
  private def handleClient(socket: SocketChannel): Eru[HttpError, Unit] = {
    val cleanup: Eru[Nothing, Unit] = Eru.effect {
      activeClients.remove(socket)
      clientIps.remove(socket): Unit
      replayBytes.remove(socket): Unit
      socket.close()
    }.attempt.map(_ => ())

    val clientEffect = sslContext match {
      case Some(ctx) =>
        // TLS + Optional PROXY mode: the gate peeked 12 bytes that were not a preamble (they are
        // the start of the ClientHello) and stashed them; seed them into the TLS stream.
        val preRead = Option(replayBytes.remove(socket)).getOrElse(Array.emptyByteArray)
        for {
          sslChannel <- wrapWithTLS(socket, ctx, preRead)
          _ <-
            if sslChannel.isHttp2 then handleHttp2Connection(sslChannel, socket, Some(sslChannel), None)
            else handleRequestLoop(sslChannel, socket, Array.emptyByteArray)
        } yield ()
      case None =>
        val seed = Option(replayBytes.remove(socket)).getOrElse(Array.emptyByteArray)
        classifyPlaintextConnection(socket, seed, config.enableHttp2).flatMap {
          case PlaintextRoute.Http1(requestSeed) =>
            handleRequestLoop(socket, socket, requestSeed)
          case PlaintextRoute.H2c(preface) =>
            Eru.effect {
              try socket.socket().setSoTimeout(0)
              catch { case _: Exception => () }
            }.attempt.flatMap(_ => handleHttp2Connection(socket, socket, None, Some(preface)))
          case PlaintextRoute.Reject(error) =>
            writeBufferPool.withResource { buf =>
              sendParseErrorResponse(socket, buf, error, isHeadRequest = false)
            }.eru
          case PlaintextRoute.Close =>
            Eru.unit
        }
    }

    clientEffect.ensure(cleanup)
  }

  /** Handle an HTTP/2 connection.
    *
    * Uses H2ServerConnection to process HTTP/2 frames and handle requests.
    *
    * Response handlers are forked to prevent a flow-control deadlock. Without forking, large
    * responses (>65KB initial window) would block on sendData() waiting for WINDOW_UPDATE frames,
    * but no fiber would be reading frames from the socket to receive those WINDOW_UPDATE frames.
    *
    * By forking the response handler, the main loop continues reading frames (which processes
    * WINDOW_UPDATE via handleWindowUpdate), allowing blocked response fibers to wake up and
    * continue sending data.
    *
    * Requests are converted and validated the same way the HTTP/1.1 path does: the Host rule keys
    * on HTTP_1_1 and Content-Length/TE cannot co-occur in HTTP/2, so the shared validation is safe.
    * Conversion failures (missing pseudo-headers, invalid :scheme, control characters in
    * :path/:authority) are malformed requests per RFC 9113 Section 8.1.1 and answer 400 on the
    * stream, as do validation failures; neither tears the connection.
    *
    * Streaming responses use `H2ServerConnection.sendStreamingResponse`: response headers are
    * validated and written as HEADERS without END_STREAM, then chunks are pulled one at a time
    * during the response. A handler failure or invalid response before headers keeps the existing
    * 500 mapping; a producer failure after headers sends one RST_STREAM(INTERNAL_ERROR) with no 500
    * and no exception text. Peer RST_STREAM, peer GOAWAY, and write failures stop pulling and run
    * producer finalizers. HEAD responses and bodyless statuses never pull a streaming body and emit
    * HEADERS with END_STREAM and no DATA. Response body bytes for fixed bodies are read from
    * `unsafeArray` — zero-copy, since `sendResponse` only reads the array when serializing DATA
    * frames.
    */
  private def handleHttp2Connection(
    channel: ReadableByteChannel & WritableByteChannel,
    rawSocket: SocketChannel,
    tlsChannel: Option[SSLSocketChannel],
    preReadPreface: Option[Array[Byte]]
  ): Eru[HttpError, Unit] = {
    val responseWriteTimeout = Some(
      FiniteDuration(config.responseWriteTimeout.toNanos, scala.concurrent.duration.NANOSECONDS)
    )
    val accepted: Eru[HttpError, H2ServerConnection] = preReadPreface match {
      case Some(preface) =>
        val accept = H2ServerConnection
          .accept(channel, H2Settings.default, config.maxRequestSize.toLong, responseWriteTimeout, preface)
          .mapError(h2ErrorToHttpError)
        if config.readHeaderTimeout.isFinite && config.readHeaderTimeout > Duration.Zero then
          accept
            .timeout(java.time.Duration.ofMillis(config.readHeaderTimeout.toMillis))
            .attempt
            .flatMap {
              case Result.Success(h2conn) => Eru.succeed(h2conn)
              case Result.Failure(_: java.util.concurrent.TimeoutException) =>
                Eru.effect {
                  try rawSocket.close()
                  catch { case _: Exception => () }
                }.attempt.flatMap(_ =>
                  Eru.fail(HttpError.TimeoutError(s"HTTP/2 h2c handshake timeout after ${config.readHeaderTimeout}"))
                )
              case Result.Failure(httpError: HttpError) => Eru.fail(httpError)
              case Result.Failure(error: Throwable) =>
                val detail = Option(error.getMessage).getOrElse(error.getClass.getSimpleName)
                Eru.fail(HttpError.NetworkError(s"HTTP/2 h2c handshake failed: $detail", Some(error)))
            }
        else accept
      case None =>
        H2ServerConnection
          .accept(channel, H2Settings.default, config.maxRequestSize.toLong, responseWriteTimeout)
          .mapError(h2ErrorToHttpError)
    }
    accepted.flatMap { h2conn =>
      val transportChannel = tlsChannel.getOrElse(channel)
      h2conn
        .serveRequestsWithTrailers((streamId, h2Headers, body, trailers) =>
          handleH2Request(h2conn, rawSocket, streamId, h2Headers, body, trailers)
        )
        .attempt
        .flatMap {
          case Result.Success(_) =>
            Eru.unit
          case Result.Failure(H2ServerConnection.PeerGoaway) =>
            peerGoingAway(h2conn, transportChannel, rawSocket)
          case Result.Failure(error: H2Error) =>
            Eru.fail(h2ErrorToHttpError(error))
        }
    }
  }

  /** Answer a peer GOAWAY with GOAWAY(NoError) and close the connection gracefully.
    *
    * The peer's error code is recorded in the connection state. The answer always uses NoError, so
    * an unknown peer code is never echoed. A TLS channel sends close_notify through
    * `SSLSocketChannel.gracefulClose`; a plaintext h2c socket uses the same bounded shutdownOutput
    * plus input drain without TLS calls. Draining prevents a queued PING from turning the close
    * into RST.
    */
  private def peerGoingAway(
    h2conn: H2ServerConnection,
    channel: ReadableByteChannel & WritableByteChannel,
    rawSocket: SocketChannel
  ): Eru[HttpError, Unit] = {
    h2conn.shutdown().attempt.flatMap { _ =>
      Eru.effect {
        channel match {
          case ssl: SSLSocketChannel => ssl.gracefulClose(h2GoawayDrain)
          case _ => gracefulClosePlaintext(rawSocket, h2GoawayDrain)
        }
      }.mapError(e => HttpError.NetworkError(s"HTTP/2 graceful close failed: ${e.getMessage}", Some(e)))
    }
  }

  /** Bounded plaintext drain and close after a peer GOAWAY: mirrors
    * `SSLSocketChannel.gracefulClose` without any TLS close_notify write.
    */
  private def gracefulClosePlaintext(socket: SocketChannel, drainTimeout: FiniteDuration): Unit = {
    if socket.isOpen then {
      val rawSocket = socket.socket()
      try rawSocket.shutdownOutput()
      catch { case _: Exception => () }
      try {
        val deadline = System.nanoTime() + drainTimeout.toNanos
        val input = rawSocket.getInputStream
        val drainBuffer = new Array[Byte](8192)
        var done = false
        while !done && System.nanoTime() < deadline do {
          val remainingMillis = math.max(1L, (deadline - System.nanoTime()) / 1_000_000L).toInt
          rawSocket.setSoTimeout(remainingMillis)
          try {
            val read = input.read(drainBuffer)
            if read < 0 then done = true
          } catch {
            case _: java.net.SocketTimeoutException => done = true
            case _: java.io.IOException => done = true
          }
        }
      } catch {
        case _: Exception => ()
      } finally {
        try socket.close()
        catch { case _: Exception => () }
      }
    }
  }

  /** Convert, dispatch, and respond to one HTTP/2 request.
    *
    * Handler responses are validated with `Response.validate` before writing. An invalid handler
    * response answers 500 through `errorToResponse` with valid headers and body. A `Body.Stream`
    * response is written through `sendStreamingResponse` after validation and header writing;
    * errors from that write are post-header failures and never map to a 500. A
    * `Body.StreamWithTrailers` response streams chunks and terminates with a trailing HEADERS block
    * carrying END_STREAM; a declared `contentLength` or explicit `Content-Length` is rejected
    * before headers with 500 `InvalidResponse` without pulling chunks or evaluating the trailer
    * effect. HEAD responses, bodyless statuses, and empty fixed bodies emit HEADERS with END_STREAM
    * and no DATA, and a HEAD response never pulls its streaming body or evaluates its trailer
    * effect.
    */
  private def handleH2Request(
    h2conn: H2ServerConnection,
    rawSocket: SocketChannel,
    streamId: Int,
    h2Headers: List[(String, String)],
    body: Body,
    trailers: InboundTrailers
  ): Eru[Nothing, Unit] = {
    val requestEffect: Eru[HttpError, Response[Body]] =
      convertH2RequestToRequest(h2Headers, body, trailers)
        .mapError(e => HttpError.InvalidRequest(InvalidRequest(e.message, "RFC 9113")))
        .flatMap { request =>
          // Expose the resolved client address on the request (see resolveClientAddress):
          // the same resolution PerIpGovernor uses, so both surfaces agree.
          val decorated = request.copy(clientAddress = resolveClientAddress(request, rawSocket))
          decorated.validate.mapError(HttpError.InvalidRequest.apply).flatMap { validRequest =>
            checkStrictPath(validRequest) match {
              case Some(err) => errorToResponse(err)
              case None =>
                checkRequestRate(validRequest, rawSocket).flatMap {
                  case Some(retryAfterSeconds) => tooManyRequestsResponse(retryAfterSeconds)
                  case None => handler(validRequest)
                }
            }
          }
        }
    val isHeadRequest = h2Headers.exists { case (name, value) => name == ":method" && value == "HEAD" }
    val handlerEffect = requestEffect.attempt.flatMap { handlerResult =>
      val responseEffect = handlerResult match {
        case Result.Success(resp) => Eru.succeed(resp)
        case Result.Failure(httpError: HttpError) => errorToResponse(httpError)
      }

      responseEffect.flatMap { response =>
        val validatedEffect: Eru[HttpError, Response[Body]] =
          response.validate.attempt.flatMap {
            case Result.Success(valid) =>
              valid.body match {
                case stream: Body.StreamWithTrailers
                    if stream.contentLength.isDefined || valid.headers.contains(HeaderNames.ContentLength) =>
                  errorToResponse(
                    HttpError.InvalidResponse(
                      InvalidResponse(
                        "Response trailers require contentLength = None",
                        "RFC 9113 Section 8.1"
                      )
                    )
                  )
                case _ => Eru.succeed(valid)
              }
            case Result.Failure(invalid) => errorToResponse(HttpError.InvalidResponse(invalid))
          }

        validatedEffect.flatMap { validated =>
          val statusCode = validated.status.value
          val responseHeaders = validated.headers.toList.map { case (name, value) =>
            (name.toLowerCase(java.util.Locale.ROOT), value)
          }
          val bodyless = isHeadRequest || !validated.status.allowsResponseBody

          validated.body match {
            case Body.Empty =>
              h2conn.sendResponse(streamId, statusCode, responseHeaders, None).mapError(h2ErrorToHttpError)

            case t: Body.Text =>
              if bodyless || t.isEmpty then
                h2conn.sendResponse(streamId, statusCode, responseHeaders, None).mapError(h2ErrorToHttpError)
              else
                h2conn
                  .sendResponse(streamId, statusCode, responseHeaders, Some(t.bytes.unsafeArray))
                  .mapError(h2ErrorToHttpError)

            case Body.Binary(bytes, _) =>
              if bodyless || bytes.isEmpty then
                h2conn.sendResponse(streamId, statusCode, responseHeaders, None).mapError(h2ErrorToHttpError)
              else
                h2conn
                  .sendResponse(streamId, statusCode, responseHeaders, Some(bytes.unsafeArray))
                  .mapError(h2ErrorToHttpError)

            case stream: Body.Stream =>
              if bodyless then
                h2conn.sendResponse(streamId, statusCode, responseHeaders, None).mapError(h2ErrorToHttpError)
              else
                h2conn
                  .sendStreamingResponse(
                    streamId,
                    statusCode,
                    responseHeaders,
                    safeStreamingBody(stream.chunks),
                    stream.contentLength
                  )
                  .mapError(h2ErrorToHttpError)

            case stream: Body.StreamWithTrailers =>
              if bodyless then
                h2conn.sendResponse(streamId, statusCode, responseHeaders, None).mapError(h2ErrorToHttpError)
              else
                h2conn
                  .sendStreamingResponse(
                    streamId,
                    statusCode,
                    responseHeaders,
                    safeStreamingBody(stream.chunks),
                    contentLength = None,
                    trailers = Some(safeTrailerProducer(stream.trailers))
                  )
                  .mapError(h2ErrorToHttpError)
          }
        }
      }
    }

    forkH2Handler(handlerEffect).map(_ => ())
  }

  /** Fork one HTTP/2 request handler as a daemon child of the connection fiber's structured scope
    * and register it in `handlerTracker` so `shutdown` awaits its finalizer within
    * `gracefulShutdownTimeout`.
    *
    * The connection fiber runs inside a structured scope, where a non-daemon fork is joined by that
    * scope; `forkDaemon` lets the connection scope interrupt the handler without an unbounded
    * await. On connection end (including shutdown) the connection scope interrupts the handler
    * exactly once. The explicit tracker entry gives `drainHandlerTracker` the bounded await path
    * without issuing a second interrupt. One completed entry is pruned per fork so the tracker
    * stays bounded across many requests.
    */
  private def forkH2Handler(effect: Eru[HttpError, Unit]): Eru[Nothing, Unit] =
    runtime.forkDaemon(effect).map { fiber =>
      fiber match {
        case unified: UnifiedFiber[?, ?] =>
          val queue = handlerTracker.queue
          queue.offer(unified)
          Option(queue.poll()).foreach { candidate =>
            val active = candidate.currentState match {
              case _: UnifiedFiberState.Active[?, ?] => true
              case _: UnifiedFiberState.Completed[?, ?] => false
            }
            if active then queue.offer(candidate): Unit
          }
        case _ => ()
      }
      ()
    }

  /** Wrap a `Body.Stream` producer effect so a defect while evaluating the producer becomes a typed
    * `ChunkStream.Fail` instead of escaping the streaming write. The resulting pull failure is
    * mapped by `sendStreamingResponse` to one RST_STREAM(INTERNAL_ERROR) after HEADERS.
    */
  private def safeStreamingBody(effect: Eru[Nothing, ChunkStream]): ChunkStream =
    ChunkStream.eval(
      runtime.fork(effect).flatMap { fiber =>
        fiber.await.flatMap {
          case Exit.Success(stream) => Eru.succeed(stream)
          case Exit.Failure(_) =>
            Eru.succeed(ChunkStream.fail(HttpError.NetworkError("Streaming response producer failed", None)))
          case Exit.Die(_) =>
            Eru.succeed(ChunkStream.fail(HttpError.NetworkError("Streaming response producer failed", None)))
          case Exit.Interrupt(_, cause) =>
            Eru.interruptibleBlocking {
              throw new InterruptedException(cause.toString)
            }
        }
      }
    )

  /** Wrap the trailer producer effect so a defect becomes a typed failure. The HTTP/2 writer maps
    * any producer failure to one RST_STREAM(INTERNAL_ERROR) with no exception text after response
    * HEADERS have been sent.
    */
  private def safeTrailerProducer(
    effect: Eru[HttpError, List[(String, String)]]
  ): Eru[H2Error, List[(String, String)]] =
    runtime.fork(effect).flatMap { fiber =>
      fiber.await.flatMap {
        case Exit.Success(fields) => Eru.succeed(fields)
        case Exit.Failure(_) => Eru.fail(H2Error.NetworkError("Trailer producer failed", None))
        case Exit.Die(_) => Eru.fail(H2Error.NetworkError("Trailer producer failed", None))
        case Exit.Interrupt(_, cause) =>
          Eru.interruptibleBlocking {
            throw new InterruptedException(cause.toString)
          }
      }
    }

  private def hasControlChars(s: String): Boolean =
    s.exists(c => c < 0x20 || c == 0x7f)

  /** Convert HTTP/2 headers to an eru-http Request.
    *
    * :scheme is restricted to "http" and "https" by server policy; RFC 9113 Section 8.3.1 states
    * that ":scheme" is not restricted to "http" and "https" schemed URIs, so this is a stricter
    * choice than the RFC requires. Pseudo-header values must not carry control characters. Unlike
    * the byte-faithful HTTP/1.1 path posture (documented in SECURITY.md, where strictPathValidation
    * is opt-in), RFC 9113 mandates validation here, so CR/LF and NUL never reach the URI parser or
    * the handler from an H2 request.
    */
  private def convertH2RequestToRequest(
    h2Headers: List[(String, String)],
    body: Body,
    trailers: InboundTrailers
  ): Eru[HttpError, Request[Body]] = {
    val headerMap = h2Headers.toMap

    for {
      methodStr <- Eru.fromOption(
        headerMap.get(":method"),
        HttpError.ProtocolError("Missing :method pseudo-header", "RFC 9113 Section 8.3.1")
      )
      pathStr <- Eru.fromOption(
        headerMap.get(":path"),
        HttpError.ProtocolError("Missing :path pseudo-header", "RFC 9113 Section 8.3.1")
      )
      schemeStr <- Eru.fromOption(
        headerMap.get(":scheme"),
        HttpError.ProtocolError("Missing :scheme pseudo-header", "RFC 9113 Section 8.3.1")
      )
      authority = headerMap.get(":authority")

      _ <-
        if schemeStr == "http" || schemeStr == "https" then Eru.unit
        else
          Eru.fail(
            HttpError.ProtocolError(s"Invalid :scheme pseudo-header value: $schemeStr", "RFC 9113 Section 8.3.1")
          )
      _ <-
        if hasControlChars(pathStr) then
          Eru.fail(HttpError.ProtocolError("Control character in :path pseudo-header", "RFC 9113 Section 8.3.1"))
        else Eru.unit
      _ <- authority match {
        case Some(a) if hasControlChars(a) =>
          Eru.fail(HttpError.ProtocolError("Control character in :authority pseudo-header", "RFC 9113 Section 8.3.1"))
        case _ => Eru.unit
      }

      method <- Method.parse(methodStr).mapError(e => HttpError.InvalidMethod(e))

      uriStr = authority match {
        case Some(host) => s"$schemeStr://$host$pathStr"
        case None => pathStr
      }
      uri <- Uri.parse(uriStr).mapError(e => HttpError.InvalidUri(e))

      regularHeaders = h2Headers.filter { case (name, _) => !name.startsWith(":") }
      hostValues = regularHeaders.collect { case (name, value) if name.equalsIgnoreCase("host") => value }
      _ <-
        if hostValues.size > 1 then
          // RFC 9110 Section 7.2: a request with multiple Host fields is invalid.
          Eru.fail(HttpError.ProtocolError("Duplicate Host header", "RFC 9110 Section 7.2"))
        else Eru.unit
      _ <- authority match {
        // RFC 9113 Section 8.3.1: when both :authority and Host are present, they must agree.
        case Some(a) if hostValues.size == 1 && hostValues.head != a =>
          Eru.fail(HttpError.ProtocolError("Host header does not match :authority", "RFC 9113 Section 8.3.1"))
        case _ => Eru.unit
      }
      headersToBuild = authority match {
        case Some(a) if hostValues.isEmpty => regularHeaders :+ ("Host", a)
        case _ => regularHeaders
      }
      headers <- headersToBuild.foldLeft(Eru.succeed(Headers.empty): Eru[HttpError, Headers]) {
        case (acc, (name, value)) =>
          acc.flatMap(_.add(name, value).mapError(e => HttpError.ProtocolError(s"Invalid header: $e", "RFC 9113")))
      }

    } yield Request(method, uri, headers, body, HttpVersion.HTTP_2_0).withInboundTrailers(trailers)
  }

  /** Convert H2Error to HttpError. */
  private def h2ErrorToHttpError(error: H2Error): HttpError = error match {
    case H2Error.ConnectionError(code, msg) =>
      HttpError.ProtocolError(s"HTTP/2 connection error ($code): ${msg.getOrElse("unknown")}", "RFC 9113")
    case H2Error.StreamError(streamId, code, msg) =>
      HttpError.ProtocolError(s"HTTP/2 stream $streamId error ($code): ${msg.getOrElse("unknown")}", "RFC 9113")
    case H2Error.FlowControlViolation(streamId, msg) =>
      HttpError.ProtocolError(s"HTTP/2 flow control violation on stream $streamId: $msg", "RFC 9113 Section 5.2")
    case H2Error.StreamStateViolation(streamId, msg) =>
      HttpError.ProtocolError(s"HTTP/2 stream state violation on stream $streamId: $msg", "RFC 9113 Section 5.1")
    case H2Error.ProtocolViolation(msg, _) =>
      HttpError.ProtocolError(s"HTTP/2 protocol violation: $msg", "RFC 9113")
    case H2Error.InvalidPreface(msg) =>
      HttpError.ProtocolError(s"Invalid HTTP/2 connection preface: $msg", "RFC 9113 Section 3.4")
    case H2Error.InvalidFrame(msg, rfc) =>
      HttpError.ProtocolError(s"HTTP/2 frame error: $msg", rfc)
    case H2Error.CompressionError(msg) =>
      HttpError.ProtocolError(s"HTTP/2 compression error: $msg", "RFC 7541")
    case H2Error.SettingsError(msg) =>
      HttpError.ProtocolError(s"HTTP/2 settings error: $msg", "RFC 9113 Section 6.5")
    case H2Error.BodyTooLarge(streamId, size, limit) =>
      HttpError.ProtocolError(
        s"HTTP/2 stream $streamId body exceeds $limit bytes (received $size)",
        "RFC 9113"
      )
    case H2Error.NetworkError(msg, cause) =>
      HttpError.NetworkError(s"HTTP/2 network error: $msg", cause)
  }

  /** Handle requests in a loop for HTTP keep-alive support.
    *
    * Continues handling requests on the same channel until:
    *   - Connection: close header is received
    *   - An error occurs
    *   - Channel is closed by client
    *
    * A direct write buffer is borrowed from the pool for this connection's lifetime. Direct buffers
    * avoid the JVM's hidden heap→direct copy on blocking channel.write(); the pool is bounded at
    * config.maxConnections, so direct memory is capped regardless of allocation/free churn.
    * withResource handles acquire/release via bracket, so the permit is released on success,
    * failure, and interruption.
    *
    * The request loop reads keep-alive requests in two phases (mirrors nginx client_header_timeout
    * + keepalive_timeout): `idleTimeout` bounds the silent gap between the previous response and
    * the client's first byte of the next request, and `readHeaderTimeout` bounds the header phase
    * of every request — first or keep-alive — so a slow-drip client cannot stretch a header phase
    * past the Slowloris deadline.
    *
    * maxRequestSize rejects oversize bodies via HttpError.PayloadTooLarge BEFORE allocating,
    * preventing remote OOM from attacker-controlled Content-Length.
    *
    * Parse/validation failures always write a response before closing (413 with the detail message
    * for PayloadTooLarge; 408 for timeout, 400 otherwise, via errorToResponse) so well-formed
    * clients know what happened. The connection closes after any parse error because the byte
    * stream is in an undefined state — partial body bytes may still be queued, partial header
    * buffers may have been consumed, and the reader's preserved-bytes invariant for pipelining
    * assumes a clean request boundary. The RFC 9110 validators the Request type defines
    * (bodyless-method+body, HTTP/1.1 missing Host, redundant CL+TE check) are answered the same
    * way: 400 written, then close.
    */
  private def handleRequestLoop(
    channel: ReadableByteChannel & WritableByteChannel,
    socket: SocketChannel,
    seed: Array[Byte]
  ): Eru[HttpError, Unit] = {
    writeBufferPool.withResource(buf => runRequestLoop(channel, socket, buf, seed)).eru
  }

  private def runRequestLoop(
    channel: ReadableByteChannel & WritableByteChannel,
    socket: SocketChannel,
    writeBuffer: java.nio.ByteBuffer,
    seed: Array[Byte]
  ): Eru[HttpError, Unit] = {
    val reader = new org.ardaproject.eru.http.BufferedSocketReader(channel, seedBytes = seed)

    def loop(isFirstRequest: Boolean = true): Eru[HttpError, Boolean] = {
      var parsedMethod: Option[Method] = None
      val requestEffect = for {
        _ <- if !isFirstRequest then Eru.effect(reader.reset()) else Eru.unit

        // Two-phase keep-alive read (nginx client_header_timeout + keepalive_timeout semantics):
        // idleTimeout bounds the SILENT gap between the previous response and the client's first
        // byte of the next request; once bytes flow, readHeaderTimeout bounds the header phase of
        // EVERY request. The deadlines are socket-level (SO_TIMEOUT through the socket's
        // InputStream / SSLSocketChannel raw reads), so a header-phase timeout leaves the channel
        // OPEN and a 408 can still be written — the Eru .timeout wrappers below are backstops set
        // two seconds past the socket deadline and only fire if the deadline mechanism fails.
        _ <-
          if isFirstRequest || reader.hasBufferedData then {
            reader.readTimeoutMillis = config.readHeaderTimeout.toMillis.toInt
            Eru.unit
          } else {
            reader.readTimeoutMillis = config.idleTimeout.toMillis.toInt
            Eru
              .effect(reader.awaitData())
              .flatMap {
                case true => Eru.unit
                case false =>
                  Eru.fail(HttpError.NetworkError("Connection closed while keep-alive idle", None))
              }
              .mapError {
                case _: java.net.SocketTimeoutException =>
                  HttpError.TimeoutError(s"Keep-alive idle timeout after ${config.idleTimeout}")
                case _: java.util.concurrent.TimeoutException =>
                  HttpError.TimeoutError(s"Keep-alive idle timeout after ${config.idleTimeout}")
                case e: HttpError => e
                case e: Throwable => HttpError.NetworkError(e.getMessage, Some(e))
              }
          }

        requestResult <- {
          reader.readTimeoutMillis = config.readHeaderTimeout.toMillis.toInt
          // No Eru .timeout backstop here anymore: every read in the parse goes through the
          // reader's socket-level deadline (header phase) or the body deadline set below for lazy
          // pulls, and a total-duration backstop would kill legitimately slow large uploads.
          HttpParser
            .parseRequest(
              reader,
              config.maxRequestSize,
              onHeaders = continueIfExpected(channel, writeBuffer),
              onRequestLine = method => Eru.effectTotal { parsedMethod = Some(method); () }
            )
            .mapError {
              // The parser types its own read deadlines as TimeoutError; other failures are
              // HttpErrors already.
              case e: HttpError => e
            }
            .attempt
        }

        parsedRequest <- requestResult match {
          case Result.Success(req) =>
            // Request fully framed: switch the reader to the body-phase deadline for the lazy
            // chunked pulls the handler drives (Content-Length bodies were already read).
            reader.readTimeoutMillis = config.bodyReadTimeout.toMillis.toInt
            Eru.succeed(req)
          case Result.Failure(tooLarge: HttpError.PayloadTooLarge) =>
            sendPayloadTooLargeResponse(
              channel,
              writeBuffer,
              tooLarge,
              isHeadRequest = parsedMethod.contains(Method.HEAD)
            ).flatMap(_ => Eru.fail(HttpError.NetworkError("Connection closed after 413", None)))
          case Result.Failure(err) =>
            sendParseErrorResponse(
              channel,
              writeBuffer,
              err,
              isHeadRequest = parsedMethod.contains(Method.HEAD)
            ).flatMap(_ => Eru.fail(HttpError.NetworkError("Connection closed after parse error", None)))
        }

        validateResult <- parsedRequest.validate.attempt
        validated <- validateResult match {
          case Result.Success(req) => Eru.succeed(req)
          case Result.Failure(invalid) =>
            sendParseErrorResponse(
              channel,
              writeBuffer,
              HttpError.InvalidRequest(invalid),
              isHeadRequest = parsedRequest.method == Method.HEAD
            ).flatMap(_ => Eru.fail(HttpError.NetworkError("Connection closed after validation failure", None)))
        }

        request <- checkStrictPath(validated) match {
          case None => Eru.succeed(validated)
          case Some(err) =>
            sendParseErrorResponse(
              channel,
              writeBuffer,
              err,
              isHeadRequest = validated.method == Method.HEAD
            ).flatMap(_ => Eru.fail(HttpError.NetworkError("Connection closed after strict-path rejection", None)))
        }

        // Expose the resolved client address on the request (see resolveClientAddress): the same
        // resolution PerIpGovernor uses, so `RateLimit`-style consumers key on identical facts.
        decorated = request.copy(clientAddress = resolveClientAddress(request, socket))

        rateCheck <- checkRequestRate(decorated, socket)
        result <- rateCheck match {
          case Some(retryAfter) =>
            // The rate-limit path never runs the handler, so a chunked request body stream is
            // left untouched. Unread request body bytes would desync keep-alive parsing; close
            // the connection for those requests without changing bodyless keep-alive behavior.
            val hasRequestBodyStream = decorated.body match {
              case _: Body.Stream => true
              case _: Body.StreamWithTrailers => true
              case _ => false
            }
            send429Response(
              channel,
              writeBuffer,
              retryAfter,
              forceClose = hasRequestBodyStream,
              isHeadRequest = decorated.method == Method.HEAD
            )
              .map(_ => !hasRequestBodyStream && shouldKeepAlive(decorated, empty429Response))
          case None =>
            runHandlerAndWrite(decorated, channel, writeBuffer, reader)
        }
      } yield result

      requestEffect.attempt.flatMap {
        case Result.Success(true) => loop(false)
        case Result.Success(false) => Eru.succeed(false)
        case Result.Failure(_) => Eru.succeed(false)
      }
    }

    loop().map(_ => ())
  }

  /** A canonical 429 response shape used as the `response` argument to `shouldKeepAlive` after
    * we've already written the real 429 to the wire. It carries no `Connection` header, so
    * `shouldKeepAlive` falls through to the request's connection preference — i.e. HTTP/1.1
    * keep-alive remains keep-alive, HTTP/1.0 or explicit `Connection: close` remains closing. Rate
    * limiting does not force-close a client's connection for bodyless or in-memory requests; a
    * chunked request body stream still open when the 429 is written forces `Connection: close`.
    */
  private val empty429Response: Response[Body] =
    Response(StatusCode.TooManyRequests, Headers.empty, Body.Empty)

  /** If `config.strictPathValidation` is enabled, check the request path for control characters
    * (0x00–0x1F and 0x7F). Returns `Some(HttpError.InvalidRequest)` on rejection so the caller can
    * surface a 400 via `sendParseErrorResponse`. Otherwise `None`.
    *
    * This is a pure check — no decoding, no normalization. Percent-encoded bytes (`%00`, `%2f`,
    * etc.) are untouched: `%`, `0`, `0` are all printable ASCII and pass.
    */
  private def checkStrictPath(request: Request[Body]): Option[HttpError] =
    if !config.strictPathValidation then None
    else {
      val path = request.uri.path
      path.find(c => c < 0x20 || c == 0x7f).map { c =>
        HttpError.InvalidRequest(
          InvalidRequest(
            s"Request path contains control character (U+${"%04X".format(c.toInt)})",
            "RFC 9110 Section 4 / RFC 3986 Section 3.3"
          )
        )
      }
    }

  /** Run the request-rate check. Returns:
    *   - `None` — governance disabled or request allowed. Caller proceeds with the handler.
    *   - `Some(retryAfterSeconds)` — over-budget. Caller MUST write a 429 response.
    */
  private def checkRequestRate(request: Request[Body], socket: SocketChannel): Eru[Nothing, Option[Int]] =
    Eru.succeed {
      if !config.perIpGovernanceEnabled then None
      else
        perIpGovernor.flatMap { governor =>
          Option(clientIps.get(socket)).flatMap { case (peerAddr, _) =>
            val subjectIp = resolveRateLimitIp(request, IpKey.fromInetAddress(peerAddr))
            governor.tryAcquireRequest(subjectIp) match {
              case PerIpGovernor.AcquireResult.Ok => None
              case _ => Some(governor.requestRateRetryAfterSeconds(subjectIp))
            }
          }
        }
    }

  /** Tracks consumption of one chunked request `Body.Stream` so the server can close the connection
    * whenever the handler leaves body bytes unread or observes a stream failure.
    */
  private final class RequestBodyStreamTracker {
    private val completed = new AtomicBoolean(false)
    private val failed = new AtomicBoolean(false)

    def wrap(stream: ChunkStream): ChunkStream =
      ChunkStream.eval {
        stream.pull.attempt.map {
          case Result.Success(None) =>
            completed.set(true)
            ChunkStream.Empty
          case Result.Success(Some((chunk, rest))) =>
            ChunkStream.single(chunk) ++ wrap(rest)
          case Result.Failure(error) =>
            failed.set(true)
            ChunkStream.fail(error)
        }
      }

    def isCleanlyConsumed: Boolean = completed.get() && !failed.get()
  }

  /** Wrap a parsed request `Body.Stream` in a consumption tracker. In-memory bodies are returned
    * unchanged. The handler still sees the same stream metadata and chunk bytes.
    */
  private def trackRequestBody(
    request: Request[Body]
  ): Eru[HttpError, (Request[Body], Option[RequestBodyStreamTracker])] =
    request.body match {
      case streamBody: Body.Stream =>
        val tracker = new RequestBodyStreamTracker
        streamBody.chunks.map { rawStream =>
          val tracked = tracker.wrap(rawStream)
          val trackedBody = Body.Stream(Eru.succeed(tracked), streamBody.contentLength, streamBody.mediaType)
          (request.copy(body = trackedBody), Some(tracker))
        }
      case _ =>
        Eru.succeed((request, None))
    }

  /** Replace any response `Connection` header with `Connection: close`. */
  private def withForcedConnectionClose(response: Response[Body]): Eru[Nothing, Response[Body]] = {
    val withoutConnection = response.headers.remove(HeaderNames.Connection)
    withoutConnection
      .add(HeaderNames.Connection, "close")
      .attempt
      .map {
        case Result.Success(headers) => response.copy(headers = headers)
        case Result.Failure(_) => response
      }
  }

  /** Run the user handler for `request`, convert its result to a response, handle WebSocket
    * upgrade, write the response to the wire, and decide whether to keep the connection alive.
    *
    * Extracted from the for-comprehension inside `runRequestLoop` so the rate-limit path can
    * short-circuit before ever reaching the handler.
    *
    * Request streaming bodies are tracked so that a response whose request stream was not consumed
    * to clean `None` (untouched, partially consumed, or failed, including handler-mapped error
    * responses) is written with `Connection: close` and the keep-alive loop ends. Response status,
    * body, and other headers are unchanged.
    *
    * Pending-WebSocket registry discipline: if the handler answers a marked 101, its registry entry
    * is claimed (removed) here — immediately on handler return, before the write — so a failed or
    * interrupted write cannot strand the process-global entry. If the handler fails or answers
    * anything else, `dropPendingFor` reclaims whatever the handler may have registered for this
    * request (a wrapping middleware can discard a marked 101 after the insert).
    *
    * Handler responses are validated with `Response.validate` before writing. An invalid response
    * (a body on 1xx/204/304/205, a missing required header, or `Content-Length` together with
    * `Transfer-Encoding`) answers 500 through `errorToResponse`, with framing prepared by
    * `addConnectionHeader`; the error response is not revalidated, and the WebSocket upgrade guard
    * uses the final response.
    */
  private def runHandlerAndWrite(
    request: Request[Body],
    channel: ReadableByteChannel & WritableByteChannel,
    writeBuffer: java.nio.ByteBuffer,
    reader: org.ardaproject.eru.http.BufferedSocketReader
  ): Eru[HttpError, Boolean] =
    for {
      tracked <- trackRequestBody(request)
      (handlerRequest, bodyTracker) = tracked
      handlerResult <- handler(handlerRequest).attempt

      claimed: Option[WebSocketServer.PendingWebSocket] <- handlerResult match {
        case Result.Success(resp) if WebSocketServer.isUpgradeResponse(resp) =>
          Eru.succeed(WebSocketServer.getHandlerId(resp).flatMap(WebSocketServer.retrieveHandler))
        case Result.Success(_) =>
          Eru.succeed { WebSocketServer.dropPendingFor(handlerRequest); None }
        case Result.Failure(_) =>
          Eru.succeed { WebSocketServer.dropPendingFor(handlerRequest); None }
      }

      baseResponse <- handlerResult match {
        case Result.Success(resp) => Eru.succeed(resp)
        case Result.Failure(httpError: HttpError) => errorToResponse(httpError)
      }

      framed <- addConnectionHeader(handlerRequest, baseResponse).attempt.flatMap {
        case Result.Success(resp) => Eru.succeed(resp)
        case Result.Failure(error @ HttpError.InvalidResponse(_)) =>
          errorToResponse(error).flatMap(addConnectionHeader(handlerRequest, _))
        case Result.Failure(error) => Eru.fail(error)
      }

      response <- framed.validate.attempt.flatMap {
        case Result.Success(valid) => Eru.succeed(valid)
        case Result.Failure(invalid) =>
          errorToResponse(HttpError.InvalidResponse(invalid)).flatMap(addConnectionHeader(handlerRequest, _))
      }

      requestBodyUnconsumed = bodyTracker.exists(tracker => !tracker.isCleanlyConsumed)

      responseWithConnection <-
        if requestBodyUnconsumed then withForcedConnectionClose(response)
        else Eru.succeed(response)

      isWebSocketUpgrade = claimed.isDefined && WebSocketServer.isUpgradeResponse(response)

      responseToSend =
        if isWebSocketUpgrade then
          responseWithConnection.copy(headers = responseWithConnection.headers.remove("X-WebSocket-Handler-Id"))
        else responseWithConnection

      _ <- writeResponseForMethod(
        channel,
        responseToSend,
        writeBuffer,
        isHeadRequest = handlerRequest.method == Method.HEAD
      )

      keepAlive <-
        if isWebSocketUpgrade then {
          claimed match {
            case Some(pending) =>
              val wsConn = NativeServerWebSocketConnection.create(
                channel,
                reader,
                pending.config,
                pending.subprotocol,
                pending.request
              )
              pending.handler(wsConn).attempt.map(_ => false)
            case None =>
              Eru.succeed(!requestBodyUnconsumed && shouldKeepAlive(handlerRequest, responseToSend))
          }
        } else Eru.succeed(!requestBodyUnconsumed && shouldKeepAlive(handlerRequest, responseToSend))
    } yield keepAlive

  /** Check if connection should be kept alive based on request/response headers.
    *
    * A response or request `Connection: close` closes the connection. Default for HTTP/1.1 is
    * keep-alive; HTTP/1.0 stays open only when the response explicitly says `keep-alive`.
    */
  private def shouldKeepAlive(request: Request[Body], response: Response[Body]): Boolean = {
    val responseConnection =
      response.headers.getFirst(HeaderNames.Connection).map(_.value.toLowerCase(java.util.Locale.ROOT))

    if responseConnection.contains("close") then false
    else {
      val requestConnection =
        request.headers.getFirst(HeaderNames.Connection).map(_.value.toLowerCase(java.util.Locale.ROOT))

      if requestConnection.contains("close") then false
      else {
        request.version == HttpVersion.HTTP_1_1 || responseConnection.contains("keep-alive")
      }
    }
  }

  /** Body-derived HTTP/1.1 framing, matching the serialization performed by `HttpWriter`.
    */
  private enum BodyFraming {
    case Fixed(length: Long)
    case Chunked
  }

  private def bodyFraming(body: Body): BodyFraming =
    body match {
      case Body.Empty => BodyFraming.Fixed(0L)
      case text: Body.Text => BodyFraming.Fixed(text.bytes.length.toLong)
      case binary: Body.Binary => BodyFraming.Fixed(binary.value.length.toLong)
      case Body.Stream(_, Some(length), _) => BodyFraming.Fixed(length)
      case Body.Stream(_, None, _) => BodyFraming.Chunked
      case Body.StreamWithTrailers(_, Some(length), _, _) => BodyFraming.Fixed(length)
      case Body.StreamWithTrailers(_, None, _, _) => BodyFraming.Chunked
    }

  private def invalidResponse(reason: String, rfc: String): HttpError =
    HttpError.InvalidResponse(org.ardaproject.eru.http.InvalidResponse(reason, rfc))

  private def parseContentLength(value: String): Option[Long] =
    if value.isEmpty || !value.forall(ch => ch >= '0' && ch <= '9') then None
    else value.toLongOption

  /** Validate or add HTTP/1.1 framing headers so they agree with the body serialization.
    *
    * The body is the framing source. Fixed bodies (`Body.Empty`, `Body.Text`, `Body.Binary`, and
    * `Body.Stream` with a declared content length) require a matching `Content-Length`;
    * `Body.Stream` without a declared content length requires `Transfer-Encoding: chunked`.
    * `Body.StreamWithTrailers` requires chunked framing: a declared `contentLength` or an explicit
    * `Content-Length` header is rejected before headers with the trailer framing error, and
    * otherwise `Transfer-Encoding: chunked` is required and generated when missing. Explicit
    * framing headers are rejected before writing when both fields are present, when a field is
    * duplicated, when `Content-Length` is not a non-negative decimal integer or does not match a
    * fixed body or appears on a stream without a declared length, or when `Transfer-Encoding` is
    * not exactly `chunked` or appears on a fixed-length body.
    */
  private def prepareFraming(response: Response[Body]): Eru[HttpError, Response[Body]] = {
    val framing = bodyFraming(response.body)
    val contentLengths = response.headers.get(HeaderNames.ContentLength).getOrElse(Nil)
    val transferEncodings = response.headers.get(HeaderNames.TransferEncoding).getOrElse(Nil)
    val isTrailerBody = response.body match {
      case _: Body.StreamWithTrailers => true
      case _ => false
    }
    val trailerDeclaredLength = response.body match {
      case Body.StreamWithTrailers(_, Some(_), _, _) => true
      case _ => false
    }

    val preparedHeaders: Eru[HttpError, Headers] =
      if isTrailerBody && (trailerDeclaredLength || contentLengths.nonEmpty) then
        Eru.fail(
          invalidResponse(
            "Response trailers require chunked transfer coding",
            "RFC 9112 Section 7.1.2"
          )
        )
      else if contentLengths.nonEmpty && transferEncodings.nonEmpty then
        Eru.fail(
          invalidResponse(
            "Content-Length and Transfer-Encoding headers are mutually exclusive",
            "RFC 9110 Section 6.1"
          )
        )
      else if contentLengths.size > 1 then
        Eru.fail(invalidResponse("Duplicate Content-Length header", "RFC 9112 Section 6.2"))
      else if transferEncodings.size > 1 then
        Eru.fail(invalidResponse("Duplicate Transfer-Encoding header", "RFC 9112 Section 6.1"))
      else
        (contentLengths.headOption, transferEncodings.headOption) match {
          case (Some(header), _) =>
            val raw = header.value.trim
            parseContentLength(raw) match {
              case None =>
                Eru.fail(
                  invalidResponse(
                    s"Content-Length must be a non-negative decimal integer: $raw",
                    "RFC 9110 Section 8.6"
                  )
                )
              case Some(length) =>
                framing match {
                  case BodyFraming.Chunked =>
                    Eru.fail(
                      invalidResponse(
                        "Content-Length cannot frame a Body.Stream without a declared content length",
                        "RFC 9110 Section 8.6"
                      )
                    )
                  case BodyFraming.Fixed(actual) if length != actual =>
                    Eru.fail(
                      invalidResponse(
                        s"Content-Length $length does not match body length $actual",
                        "RFC 9110 Section 8.6"
                      )
                    )
                  case BodyFraming.Fixed(_) => Eru.succeed(response.headers)
                }
            }

          case (None, Some(header)) =>
            val trimmed = header.value.trim
            val normalized = trimmed.toLowerCase(java.util.Locale.ROOT)
            if normalized != "chunked" then
              Eru.fail(
                invalidResponse(
                  s"Transfer-Encoding must be chunked, got: $trimmed",
                  "RFC 9112 Section 6.1"
                )
              )
            else
              framing match {
                case BodyFraming.Fixed(_) =>
                  Eru.fail(
                    invalidResponse(
                      "Transfer-Encoding: chunked cannot frame a fixed-length body",
                      "RFC 9112 Section 6.1"
                    )
                  )
                case BodyFraming.Chunked => Eru.succeed(response.headers)
              }

          case (None, None) =>
            val (name, value) = framing match {
              case BodyFraming.Fixed(length) => (HeaderNames.ContentLength, length.toString)
              case BodyFraming.Chunked => (HeaderNames.TransferEncoding, "chunked")
            }
            response.headers
              .add(name, value)
              .mapError {
                case e: HeaderName.InvalidHeaderName =>
                  invalidResponse(s"Invalid generated framing header: ${e.message}", "RFC 9110 Section 6.1")
                case e: HeaderValue.InvalidHeaderValue =>
                  invalidResponse(s"Invalid generated framing header: ${e.message}", "RFC 9110 Section 6.1")
              }
        }

    preparedHeaders.map(headers => response.copy(headers = headers))
  }

  /** Prepare response framing and add a Connection header if not present.
    *
    * HTTP/1.1 requires either Content-Length or Transfer-Encoding for message framing. The body is
    * the framing source (see `prepareFraming`): mismatched explicit framing fails with
    * `HttpError.InvalidResponse` and is never written; otherwise a missing framing header is added.
    *
    * If the client requests Connection: close, we echo it back in the response.
    */
  private def addConnectionHeader(request: Request[Body], response: Response[Body]): Eru[HttpError, Response[Body]] =
    prepareFraming(response).flatMap { resp =>
      if resp.headers.contains(HeaderNames.Connection) then {
        Eru.succeed(resp)
      } else {
        val requestConnection =
          request.headers.getFirst(HeaderNames.Connection).map(_.value.toLowerCase(java.util.Locale.ROOT))
        val connectionValue = if requestConnection.contains("close") then "close" else "keep-alive"

        resp.headers
          .add(HeaderNames.Connection, connectionValue)
          .map(newHeaders => resp.copy(headers = newHeaders))
          .attempt
          .map {
            case Result.Success(r) => r
            case Result.Failure(_) => resp
          }
      }
    }

  /** Wrap socket with TLS/SSL.
    *
    * Uses SSLEngine with blocking mode. The handshake blocks the Virtual Thread, which is efficient
    * since VTs are cheap. ALPN is used to negotiate HTTP/2 or HTTP/1.1.
    *
    * The handshake is wrapped in `.timeout(config.tlsHandshakeTimeout)` so that a
    * Slowloris-over-TLS client (opens TCP, starts ClientHello, stalls) cannot park a handler VT
    * forever. `readHeaderTimeout` only covers `parseRequest`, which runs AFTER handshake.
    *
    * Why `.timeout` and not `setSoTimeout`: `SocketChannel.read(ByteBuffer)` in blocking mode does
    * NOT honor `SO_TIMEOUT` set on the underlying `java.net.Socket` — that's a documented JDK
    * behavior. A SO_TIMEOUT-based fix would not actually trip. Eru's `.timeout` interrupts the
    * fiber via Thread.interrupt, which makes the blocking `read` throw `ClosedByInterruptException`
    * (also closing the channel), unblocking the VT immediately. The caller's cleanup chain then
    * proceeds normally.
    *
    * `tlsConfig` is guaranteed present here: this method only runs when `sslContext` is `Some`,
    * which is only built from `Some(tlsConfig)` in `NativeHttpServer.create`.
    */
  private def wrapWithTLS(
    socket: SocketChannel,
    ctx: SSLContext,
    preRead: Array[Byte]
  ): Eru[HttpError, SSLSocketChannel] = {
    /* The handshake failure is captured as a value inside the timed effect. Before eru
     * 1.0.0-alpha.8 a Throwable failing a timed effect was delivered as a defect, which bypassed
     * mapError and the caller's finalizer and left the socket open until the peer timed out.
     * 1.0.0-alpha.8 delivers the raced Throwable through the error channel (#59), so that failure
     * mode is fixed. The Either capture stays as an explicit boundary: the handshake failure is
     * classified here, where the exception is in hand, rather than relying on the runtime's
     * Throwable-to-error-channel rule. */
    val timed = Eru
      .effect[Either[Throwable, SSLSocketChannel]] {
        val tlsConfig = config.tlsConfig.getOrElse(TlsConfig.default)
        val alpnProtocols =
          if config.enableHttp2 then SSLSocketChannel.Http2Protocols else SSLSocketChannel.Http1Protocols
        try {
          val sslChannel = SSLSocketChannel.server(
            socket,
            ctx,
            alpnProtocols,
            protocols = tlsConfig.protocols,
            cipherSuites = tlsConfig.cipherSuites,
            namedGroups = tlsConfig.namedGroups,
            preRead = preRead
          )
          sslChannel.doHandshake()
          Right(sslChannel)
        } catch {
          case scala.util.control.NonFatal(error) => Left(error)
        }
      }
      .timeout(java.time.Duration.ofMillis(config.tlsHandshakeTimeout.toMillis))

    timed.flatMap {
      case Right(sslChannel) => Eru.succeed(sslChannel)
      case Left(error) =>
        val detail = Option(error.getMessage).getOrElse(error.getClass.getName)
        val logger = System.getLogger("org.ardaproject.eru.http.server.NativeHttpServer")
        logger.log(System.Logger.Level.WARNING, s"TLS handshake failed: $detail")
        logger.log(System.Logger.Level.DEBUG, s"TLS handshake detail: $detail", error)
        Eru.fail(HttpError.NetworkError(s"TLS handshake failed: $detail", Some(error)))
    }.mapError {
      case _: java.util.concurrent.TimeoutException =>
        HttpError.TimeoutError(s"TLS handshake timeout after ${config.tlsHandshakeTimeout}")
      case httpError: HttpError => httpError
      case error: Throwable =>
        val detail = Option(error.getMessage).getOrElse(error.getClass.getName)
        HttpError.NetworkError(s"TLS handshake failed: $detail", Some(error))
    }
  }

  /** Send a 429 Too Many Requests response with `Retry-After` + `X-RateLimit-*` headers.
    *
    * Called when the per-IP request rate bucket is empty. Unlike 413, the connection stays open for
    * bodyless or in-memory requests — we are rate-limiting THIS request, not terminating the
    * client. Keep-alive continues to work; subsequent requests that pass the bucket succeed
    * normally. When `forceClose` is set (the rejected request had an unconsumed chunked body
    * stream), the response carries `Connection: close`.
    */
  private def send429Response(
    channel: ReadableByteChannel & WritableByteChannel,
    writeBuffer: java.nio.ByteBuffer,
    retryAfterSeconds: Int,
    forceClose: Boolean,
    isHeadRequest: Boolean
  ): Eru[HttpError, Unit] =
    tooManyRequestsResponse(retryAfterSeconds).flatMap { response =>
      val finalResponse =
        if forceClose then withForcedConnectionClose(response) else Eru.succeed(response)
      finalResponse.flatMap { r =>
        writeResponseForMethod(channel, r, writeBuffer, isHeadRequest).attempt.map(_ => ())
      }
    }

  /** Build the canonical 429 Too Many Requests response shared by the HTTP/1.1 writer and the
    * HTTP/2 stream response path, so the body text and header values cannot drift between
    * protocols.
    */
  private def tooManyRequestsResponse(retryAfterSeconds: Int): Eru[Nothing, Response[Body]] = {
    val message = s"Too Many Requests - retry after ${retryAfterSeconds}s.\n"
    val body = Body.Text(message, None, Charset.UTF8)
    val contentLength = message.getBytes(java.nio.charset.StandardCharsets.UTF_8).length
    val resetEpoch = (System.currentTimeMillis() / 1000L) + retryAfterSeconds
    val headersEffect = Headers.empty
      .add(HeaderNames.ContentType, "text/plain; charset=utf-8")
      .flatMap(_.add(HeaderNames.ContentLength, contentLength.toString))
      .flatMap(_.add(HeaderNames.RetryAfter, retryAfterSeconds.toString))
      .flatMap(_.add("X-RateLimit-Limit", config.requestsPerSecondPerIp.toString))
      .flatMap(_.add("X-RateLimit-Remaining", "0"))
      .flatMap(_.add("X-RateLimit-Reset", resetEpoch.toString))
      .attempt
      .map {
        case Result.Success(h) => h
        case Result.Failure(_) => Headers.empty
      }

    headersEffect.map { headers =>
      Response(status = StatusCode.TooManyRequests, headers = headers, body = body)
    }
  }

  /** Resolve the client address to expose on `Request.clientAddress`.
    *
    * The same resolution `PerIpGovernor` uses, so rate limiting and this surface can never
    * disagree: the connection-level address captured at accept time (the TCP peer, or the address a
    * PROXY v2 preamble carried), then — when that address falls inside `config.trustedProxies` and
    * the request carries `X-Forwarded-For` — the leftmost untrusted XFF entry. Malformed XFF falls
    * back to the connection-level address, exactly like the rate-limit path.
    */
  private def resolveClientAddress(request: Request[Body], socket: SocketChannel): Option[ClientAddress] =
    Option(clientIps.get(socket)).map { case (addr, fromProxy) =>
      val source = if fromProxy then ClientAddress.Source.ProxyProtocol else ClientAddress.Source.TcpPeer
      val fallback = ClientAddress(addr, source)
      val peerTrusted = config.trustedProxies.exists(_.contains(IpKey.fromInetAddress(addr)))
      if !peerTrusted then fallback
      else
        request.headers.getFirst("X-Forwarded-For").flatMap(h => leftmostUntrustedIp(h.value)) match {
          case Some(ip) => ClientAddress(ip.toInetAddress, ClientAddress.Source.ForwardedFor)
          case None => fallback
        }
    }

  /** Resolve the rate-limit-subject IP for a request.
    *
    * Default is the TCP peer IP we captured at accept time. If `config.trustedProxies` is non-empty
    * AND the TCP peer falls inside one of those CIDRs AND the request carries `X-Forwarded-For`,
    * parse the header and use its leftmost untrusted IP as the real client.
    *
    * Malformed XFF values silently fall back to the TCP peer — we never let a bogus header bypass
    * rate limiting.
    */
  private def resolveRateLimitIp(request: Request[Body], tcpPeerIp: IpKey): IpKey = {
    val peerTrusted = config.trustedProxies.exists(_.contains(tcpPeerIp))
    if !peerTrusted then tcpPeerIp
    else {
      request.headers.getFirst("X-Forwarded-For") match {
        case None => tcpPeerIp
        case Some(headerValue) =>
          leftmostUntrustedIp(headerValue.value).getOrElse(tcpPeerIp)
      }
    }
  }

  /** Walk an `X-Forwarded-For` chain left-to-right, returning the leftmost IP that is NOT inside
    * any configured trusted-proxies CIDR.
    *
    * The header format is a comma-separated list: `client, proxy1, proxy2`. The leftmost entry is
    * the original client as reported by the first proxy. If every entry is a trusted proxy (e.g. a
    * pure proxy chain with no real client), return None — caller falls back to TCP peer.
    */
  private def leftmostUntrustedIp(xff: String): Option[IpKey] = {
    val parts = xff.split(',').iterator.map(_.trim).filter(_.nonEmpty)
    parts
      .flatMap(p => IpKey.parse(p))
      .find(ip => !config.trustedProxies.exists(_.contains(ip)))
  }

  /** Send a 413 Content Too Large response and mark the connection to close.
    *
    * Called when the parser rejects a request because Content-Length or cumulative chunked body
    * size exceeds `config.maxRequestSize`. We build the response manually (bypassing the normal
    * handler path) because we haven't successfully parsed a Request and must not call the user's
    * handler with invalid input.
    */
  private def sendPayloadTooLargeResponse(
    channel: ReadableByteChannel & WritableByteChannel,
    writeBuffer: java.nio.ByteBuffer,
    error: HttpError.PayloadTooLarge,
    isHeadRequest: Boolean
  ): Eru[HttpError, Unit] = {
    val body = Body.Text(error.message, None, Charset.UTF8)
    val contentLength = error.message.getBytes(java.nio.charset.StandardCharsets.UTF_8).length
    val headersEffect = Headers.empty
      .add(HeaderNames.ContentType, "text/plain; charset=utf-8")
      .flatMap(_.add(HeaderNames.ContentLength, contentLength.toString))
      .flatMap(_.add(HeaderNames.Connection, "close"))
      .attempt
      .map {
        case Result.Success(h) => h
        case Result.Failure(_) => Headers.empty
      }

    headersEffect.flatMap { headers =>
      val response = Response(status = StatusCode.ContentTooLarge, headers = headers, body = body)
      writeResponseForMethod(channel, response, writeBuffer, isHeadRequest).attempt
        .map(_ => ())
    }
  }

  /** Write an HTTP response for a request-parse failure, then close.
    *
    * `errorToResponse` already maps every HttpError to (status, message) — we just tack on a
    * `Connection: close` header because the byte stream is in an undefined state after a parse
    * failure and we cannot safely keep-alive. Body write failures are swallowed: at this point the
    * TCP peer may already be gone, and we're about to close the socket regardless.
    */
  private def sendParseErrorResponse(
    channel: ReadableByteChannel & WritableByteChannel,
    writeBuffer: java.nio.ByteBuffer,
    error: HttpError,
    isHeadRequest: Boolean
  ): Eru[HttpError, Unit] =
    errorToResponse(error).flatMap { baseResponse =>
      baseResponse.headers
        .add(HeaderNames.Connection, "close")
        .attempt
        .map {
          case Result.Success(h) => baseResponse.copy(headers = h)
          case Result.Failure(_) => baseResponse
        }
        .flatMap { response =>
          writeResponseForMethod(channel, response, writeBuffer, isHeadRequest).attempt
            .map(_ => ())
        }
    }

  /** Write an HTTP/1.1 response, suppressing body serialization for HEAD.
    *
    * Header framing is unchanged from GET; a HEAD response writes only the status line and headers,
    * so no body bytes, chunk-size lines, final zero chunk, or trailer section are emitted, and no
    * streaming body is pulled or trailer producer evaluated (RFC 9110 Section 9.3.2).
    */
  private def writeResponseForMethod(
    channel: WritableByteChannel,
    response: Response[Body],
    writeBuffer: java.nio.ByteBuffer,
    isHeadRequest: Boolean
  ): Eru[HttpError, Unit] =
    if isHeadRequest then
      HttpWriter.writeResponseHeadersWithBuffer(channel, response, writeBuffer, config.responseWriteTimeout)
    else HttpWriter.writeResponseWithBuffer(channel, response, writeBuffer, config.responseWriteTimeout)

  /** Convert HTTP error to error response
    */
  private def errorToResponse(error: HttpError): Eru[Nothing, Response[Body]] =
    Eru.succeed(ErrorResponses.toResponse(error))

  /** Stop the server.
    *
    * Signals `STOPPING=1` to systemd if a watchdog is configured, then:
    *   1. Closes every ServerSocketChannel, causing the blocking accept() in each accept loop to
    *      throw so those loops exit cleanly. The accept loops are not in handlerTracker — they are
    *      long-lived daemon-like fibers forked at startup that die when their server socket closes.
    *   2. Closes all client sockets, breaking any in-flight socket.read() calls so handler fibers
    *      unblock promptly instead of waiting for readHeaderTimeout/idleTimeout — otherwise a
    *      handler parked on a long-lived keep-alive connection could keep shutdown running for up
    *      to idleTimeout.
    *   3. Drains the handler tracker: each tracked HTTP/2 handler fiber is awaited. Interruption is
    *      owned by the connection fiber's structured scope, which interrupts its daemon handler
    *      children once when the connection ends; the drain does not issue a second interrupt. The
    *      await runs the `.ensure(cleanup)` finalizer registered in handleClient — socket close,
    *      permit release, write-buffer pool return — SYNCHRONOUSLY before shutdown returns. Each
    *      await is bounded by gracefulShutdownTimeout so a stuck handler cannot stall shutdown
    *      indefinitely.
    *
    * A second call is a no-op (`running` is only flipped true→false once).
    */
  def shutdown: Eru[HttpError, Unit] = {
    if running.compareAndSet(true, false) then {
      Watchdog
        .stopping()
        .attempt
        .flatMap(_ =>
          Eru.effect {
            serverSockets.foreach { socket =>
              try socket.close()
              catch { case _: Exception => () }
            }

            val clients = activeClients.keySet().iterator()
            while clients.hasNext() do {
              val socket = clients.next()
              try socket.close()
              catch { case _: Exception => () }
            }
            activeClients.clear()

            drainHandlerTracker(config.gracefulShutdownTimeout)
            ()
          }.mapError(e => HttpError.NetworkError(s"Error during shutdown: ${e.getMessage}", Some(e)))
        )
    } else {
      Eru.succeed(())
    }
  }

  /** Drain the handlerTracker: snapshot the tracked HTTP/2 handler fibers, await each within the
    * remaining budget, then re-poll the queue until empty or the overall deadline expires.
    *
    * Interruption belongs to each connection fiber's structured scope. Shutdown closes the server
    * sockets (so each accept loop exits and its scope interrupts its connection fibers) and the
    * client sockets (so any active connection read/write fails and the connection fiber exits);
    * when a connection fiber's scope unwinds it interrupts its daemon handler children exactly
    * once. Interrupting a handler fiber here would interrupt its finalizer thread a second time, so
    * this drain only awaits the tracked fibers.
    *
    * A snapshot alone is not enough: an HTTP/2 connection fiber that is still processing a request
    * when shutdown starts can fork a handler after an earlier snapshot. Looping re-polls the queue
    * after each pass so handlers forked after the snapshot are also awaited. Every await is bounded
    * by the remaining share of `gracefulShutdownTimeout`, so a stuck handler cannot stall shutdown
    * beyond the configured deadline. Completed fibers are awaited as well; their finalizers must
    * have run before shutdown returns. Per-fiber errors are swallowed; shutdown must complete.
    */
  private def drainHandlerTracker(gracefulShutdownTimeout: scala.concurrent.duration.Duration): Unit = {
    val queue = handlerTracker.queue
    val timeoutNanos = math.max(0L, gracefulShutdownTimeout.toNanos)
    val deadline = System.nanoTime() + timeoutNanos

    def remainingNanos(): Long = math.max(0L, deadline - System.nanoTime())

    var continue = true
    while continue do {
      val fibers = scala.collection.mutable.ListBuffer.empty[UnifiedFiber[?, ?]]
      var f = Option(queue.poll())
      while f.nonEmpty do {
        fibers += f.get
        f = Option(queue.poll())
      }

      if fibers.isEmpty then continue = false
      else {
        fibers.foreach { fiber =>
          val remaining = remainingNanos()
          if remaining > 0L then {
            try {
              fiber.await
                .timeout(java.time.Duration.ofNanos(remaining))
                .attempt
                .unsafeRunSync(): Unit
            } catch {
              case _: Exception => ()
            }
          }
        }
        if remainingNanos() <= 0L then continue = false
      }
    }
  }

  def isRunning: Boolean = running.get()
}

private[server] object NativeHttpServer {

  /** Try to enable SO_REUSEPORT for multi-threaded accept.
    *
    * Returns Some(sockets) if successful, None if SO_REUSEPORT is not supported on this platform.
    * SO_REUSEPORT is available in StandardSocketOptions since Java 9.
    */
  private def tryEnableReusePort(numAcceptors: Int): Option[List[ServerSocketChannel]] = {
    try {
      val sockets = (0 until numAcceptors).map { _ =>
        val socket = ServerSocketChannel.open()
        socket.setOption(java.net.StandardSocketOptions.SO_REUSEADDR, java.lang.Boolean.TRUE)
        socket.setOption(java.net.StandardSocketOptions.SO_REUSEPORT, java.lang.Boolean.TRUE)
        socket
      }.toList

      Some(sockets)
    } catch {
      case _: UnsupportedOperationException => None
      case _: Exception => None
    }
  }

  /** Create a native HTTP server.
    *
    * With acceptorThreads > 1, creates multiple ServerSocketChannels with SO_REUSEPORT for
    * kernel-level load balancing (Linux 3.9+). Each acceptor runs its own accept loop.
    *
    * A pool of direct write buffers (one per max-concurrent-connection, 8KB each) bounds direct
    * memory to maxConnections * 8KB regardless of connection churn and avoids the JVM's hidden
    * heap→direct buffer copy on every channel.write() call.
    *
    * The per-IP governor is built only when per-IP governance is enabled and lives for the lifetime
    * of the server; its bounded Caffeine cache self-evicts idle entries.
    */
  def create(
    config: HttpServerConfig,
    handler: RequestHandler
  )(using runtime: EruRuntime): Eru[HttpError, HttpServer] = {
    for {
      serverSockets <- Eru.effect {
        val requestedAcceptors = config.acceptorThreads.max(1)

        val (actualAcceptors, sockets) = if requestedAcceptors > 1 then {
          tryEnableReusePort(requestedAcceptors) match {
            case Some(socketsWithReusePort) =>
              (requestedAcceptors, socketsWithReusePort)
            case None =>
              System.err.println(
                "[WARN] SO_REUSEPORT not available on this JDK/platform. " +
                  s"Falling back to single-threaded accept (acceptorThreads=${requestedAcceptors} -> 1). " +
                  "For best performance on Linux, use a JDK that supports jdk.net.ExtendedSocketOptions.SO_REUSEPORT"
              )
              (1, List(ServerSocketChannel.open()))
          }
        } else {
          (1, List(ServerSocketChannel.open()))
        }

        if actualAcceptors == 1 && requestedAcceptors > 1 then {
          System.err.println("[INFO] Using single-threaded accept loop. CPU scaling will be limited.")
        } else if actualAcceptors > 1 then {
          System.err.println(
            s"[INFO] Using SO_REUSEPORT with ${actualAcceptors} acceptor threads for multi-core scaling"
          )
        }

        sockets
      }.mapError(e => HttpError.NetworkError(s"Failed to create server sockets: ${e.getMessage}", Some(e)))

      sslContext <- config.tlsConfig match {
        case Some(tlsConfig) => createSSLContext(tlsConfig).map(Some(_))
        case None => Eru.succeed(None)
      }

      connSem <- Semaphore
        .make(config.maxConnections.toLong)
        .mapError(e => HttpError.NetworkError(s"Failed to create connection semaphore: $e", None))

      writeBufferPool <- Pools
        .directByteBuffers(capacity = config.maxConnections, bufferSize = 8192)
        .mapError(e => HttpError.NetworkError(s"Failed to create write buffer pool: $e", None))

      governor =
        if config.perIpGovernanceEnabled then
          Some(
            new PerIpGovernor(
              trackedIpCap = config.trackedIpCap,
              maxConnectionsPerIp = config.maxConnectionsPerIp,
              acceptRatePerIp = config.acceptRatePerIp.toDouble,
              acceptBurstPerIp = config.acceptBurstPerIp.toDouble,
              requestsPerSecondPerIp = config.requestsPerSecondPerIp.toDouble,
              burstSizePerIp = config.burstSizePerIp.toDouble
            )
          )
        else None

      server = new NativeHttpServer(config, handler, serverSockets, sslContext, connSem, writeBufferPool, governor)

    } yield server
  }

  /** Create SSL context from TLS configuration.
    *
    * Loads server certificate and key from the configured keystore.
    */
  private def createSSLContext(tlsConfig: TlsConfig): Eru[HttpError, SSLContext] =
    Eru.effect {
      SSLContextFactory.createServerContext(tlsConfig)
    }.mapError(e => HttpError.NetworkError(s"Failed to create SSL context: ${e.getMessage}", Some(e)))
}
