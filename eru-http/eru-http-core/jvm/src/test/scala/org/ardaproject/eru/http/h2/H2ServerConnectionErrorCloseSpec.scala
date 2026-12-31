package org.ardaproject.eru.http.h2

import munit.FunSuite

import java.nio.ByteBuffer
import java.nio.channels.{ReadableByteChannel, WritableByteChannel}
import java.util.concurrent.atomic.{AtomicBoolean, AtomicReference}
import java.util.concurrent.{CountDownLatch, TimeUnit}

import org.ardaproject.eru.*
import org.ardaproject.eru.http.TestHelpers.*
import org.ardaproject.eru.http.{Body, InboundTrailers}

/** Deterministic regression tests for the HTTP/2 connection-error GOAWAY write gate. */
class H2ServerConnectionErrorCloseSpec extends FunSuite {

  given runtime: EruRuntime = EruRuntime.shared

  private final class ControlledChannel(onWrite: Array[Byte] => Unit = _ => ())
      extends WritableByteChannel
      with ReadableByteChannel {
    private val written = scala.collection.mutable.ArrayBuffer.empty[Byte]
    private var readData = Array.emptyByteArray
    private var readOffset = 0
    @volatile private var open = true

    def setReadData(data: Array[Byte]): Unit = {
      readData = data
      readOffset = 0
    }

    def writtenBytes: Array[Byte] = written.synchronized(written.toArray)

    override def read(dst: ByteBuffer): Int =
      if readOffset >= readData.length then -1
      else {
        val count = math.min(dst.remaining, readData.length - readOffset)
        dst.put(readData, readOffset, count)
        readOffset += count
        count
      }

    override def write(src: ByteBuffer): Int = {
      val bytes = new Array[Byte](src.remaining)
      src.get(bytes)
      written.synchronized { written ++= bytes }
      onWrite(bytes)
      bytes.length
    }

    override def isOpen: Boolean = open

    override def close(): Unit = { open = false }
  }

  private val postHeaders = List(
    (":method", "POST"),
    (":scheme", "https"),
    (":authority", "localhost"),
    (":path", "/malformed")
  )

  private val getHeaders = List(
    (":method", "GET"),
    (":scheme", "https"),
    (":authority", "localhost"),
    (":path", "/")
  )

  private def encodeHeaderBlock(headers: List[(String, String)]): Array[Byte] = {
    val buffer = ByteBuffer.allocate(65536)
    val _ = new HpackEncoder().encode(headers, buffer).assertSuccess
    buffer.flip()
    val block = new Array[Byte](buffer.remaining)
    buffer.get(block)
    block
  }

  private def encodeFrames(frames: List[H2ParsedFrame]): Array[Byte] = {
    val encoded = frames.map(H2FrameCodec.encode)
    val buffer = ByteBuffer.allocate(encoded.map(_.remaining).sum)
    encoded.foreach(buffer.put)
    buffer.flip()
    val bytes = new Array[Byte](buffer.remaining)
    buffer.get(bytes)
    bytes
  }

  private def parseFrames(bytes: Array[Byte]): List[H2ParsedFrame] = {
    val buffer = ByteBuffer.wrap(bytes)
    val frames = List.newBuilder[H2ParsedFrame]
    while buffer.remaining >= H2Frame.HeaderSize do {
      frames += H2FrameCodec.parseFrame(buffer).assertSuccess
    }
    frames.result()
  }

  private def renderTrailerState(state: InboundTrailers.State): String = state match {
    case InboundTrailers.State.Unavailable => "Unavailable"
    case InboundTrailers.State.Failed(error) => s"Failed(${error.getClass.getSimpleName})"
    case InboundTrailers.State.Available(fields) => s"Available(${fields.length})"
  }

  private def isGoAway(bytes: Array[Byte]): Boolean =
    bytes.length >= H2Frame.HeaderSize && (bytes(3) & 0xff) == H2Frame.FrameType.GoAway

  private def recordTrailerState(state: InboundTrailers.State, availableSeen: AtomicBoolean): Unit =
    state match {
      case _: InboundTrailers.State.Available => availableSeen.set(true): Unit
      case _ => ()
    }

  private def responseOutcomeOf(result: Result[H2Error, Unit]): String = result match {
    case Result.Success(_) => "Success"
    case Result.Failure(error) => s"Failure(${error.getClass.getSimpleName})"
  }

  private def runHandler(
    conn: H2ServerConnection,
    streamId: Int,
    body: Body,
    trailers: InboundTrailers,
    beforePull: Eru[Nothing, Unit],
    handlerDone: CountDownLatch,
    availableSeen: AtomicBoolean,
    observed: AtomicReference[String],
    responseOutcome: AtomicReference[String]
  ): Eru[Nothing, Unit] =
    beforePull.flatMap { _ =>
      trailers.read.flatMap { before =>
        Eru.effectTotal {
          recordTrailerState(before, availableSeen)
          observed.set(renderTrailerState(before)): Unit
        }.flatMap { _ =>
          body match {
            case stream: Body.Stream =>
              stream.asString().attempt.flatMap { _ =>
                trailers.read.flatMap { after =>
                  Eru.effectTotal {
                    recordTrailerState(after, availableSeen)
                    observed.set(s"${renderTrailerState(before)}|${renderTrailerState(after)}"): Unit
                  }.flatMap { _ =>
                    conn
                      .sendResponse(streamId, 200, List(("content-type", "text/plain")), None)
                      .attempt
                      .flatMap { responseResult =>
                        Eru.effectTotal {
                          responseOutcome.set(responseOutcomeOf(responseResult))
                          handlerDone.countDown()
                        }
                      }
                  }
                }
              }
            case _ =>
              Eru.effectTotal {
                handlerDone.countDown()
              }
          }
        }
      }
    }

  private def startHandler(
    conn: H2ServerConnection,
    requestPromise: Promise[Nothing, (Int, Body, InboundTrailers)],
    beforePull: Eru[Nothing, Unit],
    handlerDone: CountDownLatch,
    availableSeen: AtomicBoolean,
    observed: AtomicReference[String],
    responseOutcome: AtomicReference[String]
  ): Fiber[Nothing, Unit] =
    runtime
      .fork(
        requestPromise.await.eru.flatMap { case (streamId, body, trailers) =>
          runHandler(
            conn,
            streamId,
            body,
            trailers,
            beforePull,
            handlerDone,
            availableSeen,
            observed,
            responseOutcome
          )
        }
      )
      .assertSuccess

  test("connection-error GOAWAY rejects post-GOAWAY stream-1 WINDOW_UPDATE and response HEADERS") {
    val trailerBlock = encodeHeaderBlock(List(("x-trailer", "value")))
    val split = trailerBlock.length / 2
    val frames = List(
      H2FrameCodec.headersFrame(1, encodeHeaderBlock(postHeaders), endStream = false, endHeaders = true),
      H2FrameCodec.dataFrame(1, "body".getBytes("UTF-8"), endStream = false),
      H2FrameCodec.headersFrame(1, trailerBlock.take(split), endStream = true, endHeaders = false),
      H2FrameCodec.pingFrame(Array.fill[Byte](8)(7), ack = false)
    )
    val channel = new ControlledChannel()
    channel.setReadData(encodeFrames(frames))
    val conn = H2ServerConnection(channel).assertSuccess

    val requestPromise = Promise.make[Nothing, (Int, Body, InboundTrailers)](using runtime).assertSuccess
    val handlerDone = new CountDownLatch(1)
    val availableSeen = new AtomicBoolean(false)
    val observed = new AtomicReference[String]("")
    val responseOutcome = new AtomicReference[String]("")
    val handlerFiber = startHandler(
      conn,
      requestPromise,
      Eru.unit,
      handlerDone,
      availableSeen,
      observed,
      responseOutcome
    )
    val serverFiber = runtime
      .fork(
        conn.serveRequestsWithTrailers((streamId, _, body, trailers) =>
          requestPromise.succeed((streamId, body, trailers)).eru.map(_ => ())
        )
      )
      .assertSuccess

    try {
      assert(handlerDone.await(5, TimeUnit.SECONDS), "handler did not complete")
      serverFiber.await.attempt.unsafeRunSync(): Unit
    } finally {
      handlerFiber.interrupt(InterruptCause.Cancelled(Some("test cleanup"))).attempt.unsafeRunSync(): Unit
      serverFiber.interrupt(InterruptCause.Cancelled(Some("test cleanup"))).attempt.unsafeRunSync(): Unit
      channel.close()
      handlerFiber.await.attempt.unsafeRunSync(): Unit
      serverFiber.await.attempt.unsafeRunSync(): Unit
    }

    val written = parseFrames(channel.writtenBytes)
    val goawayIndex = written.indexWhere {
      case goaway: GoAwayFrame => goaway.errorCode == H2ErrorCode.ProtocolError.value
      case _ => false
    }
    assert(goawayIndex >= 0, s"expected GOAWAY(PROTOCOL_ERROR), got $written")
    val afterGoaway = written.drop(goawayIndex + 1)
    assert(
      !afterGoaway.exists {
        case _: WindowUpdateFrame => true
        case _ => false
      },
      s"expected no WINDOW_UPDATE after GOAWAY, got $afterGoaway; all frames: $written"
    )
    assert(
      !afterGoaway.exists {
        case frame: HeadersFrame if frame.streamId == 1 => true
        case frame: DataFrame if frame.streamId == 1 => true
        case _ => false
      },
      s"expected no stream-1 response after GOAWAY, got $afterGoaway; all frames: $written"
    )

    val recorded = observed.get()
    assert(
      recorded == "Unavailable" || recorded.startsWith("Unavailable|Failed("),
      s"unexpected trailer states: $recorded"
    )
    assert(!availableSeen.get(), "trailers must never expose Available")
    assert(!recorded.contains("Available"), s"trailers exposed fields: $recorded")
    assert(
      responseOutcome.get().startsWith("Failure"),
      s"expected handler response write rejection, got ${responseOutcome.get()}"
    )

    val freshChannel = new ControlledChannel()
    freshChannel.setReadData(
      encodeFrames(
        List(H2FrameCodec.headersFrame(1, encodeHeaderBlock(getHeaders), endStream = true, endHeaders = true))
      )
    )
    val freshConn = H2ServerConnection(freshChannel).assertSuccess
    val (freshStreamId, _, _) = freshConn.receiveRequest().assertSuccess
    assertEquals(freshStreamId, 1)
    freshConn.sendResponse(1, 200, List(("content-type", "text/plain")), None).assertSuccess
    val freshFrames = parseFrames(freshChannel.writtenBytes)
    assert(
      freshFrames.exists {
        case headers: HeadersFrame => headers.streamId == 1
        case _ => false
      },
      s"fresh connection did not deliver response HEADERS: $freshFrames"
    )
  }

  test("connection-error GOAWAY rejects handler receive-credit WINDOW_UPDATE after parse-error GOAWAY") {
    val goawayWritten = new CountDownLatch(1)
    val handlerAboutToPull = new CountDownLatch(1)
    val channel = new ControlledChannel(bytes => {
      if isGoAway(bytes) then {
        goawayWritten.countDown()
        handlerAboutToPull.await(3, TimeUnit.SECONDS): Unit
        Thread.sleep(10L)
      }
    })
    val frames = List(
      H2FrameCodec.headersFrame(1, encodeHeaderBlock(postHeaders), endStream = false, endHeaders = true),
      H2FrameCodec.dataFrame(1, "body".getBytes("UTF-8"), endStream = false),
      H2FrameCodec.dataFrame(0, Array.emptyByteArray, endStream = false)
    )
    channel.setReadData(encodeFrames(frames))
    val conn = H2ServerConnection(channel).assertSuccess

    val requestPromise = Promise.make[Nothing, (Int, Body, InboundTrailers)](using runtime).assertSuccess
    val handlerDone = new CountDownLatch(1)
    val availableSeen = new AtomicBoolean(false)
    val observed = new AtomicReference[String]("")
    val responseOutcome = new AtomicReference[String]("")
    val beforePull = Eru.effect {
      goawayWritten.await(3, TimeUnit.SECONDS): Unit
    }.attempt
      .flatMap(_ => Eru.effectTotal { handlerAboutToPull.countDown() })
    val handlerFiber = startHandler(
      conn,
      requestPromise,
      beforePull,
      handlerDone,
      availableSeen,
      observed,
      responseOutcome
    )
    val serverFiber = runtime
      .fork(
        conn.serveRequestsWithTrailers((streamId, _, body, trailers) =>
          requestPromise.succeed((streamId, body, trailers)).eru.map(_ => ())
        )
      )
      .assertSuccess

    try {
      assert(handlerDone.await(5, TimeUnit.SECONDS), "handler did not complete")
      serverFiber.await.attempt.unsafeRunSync(): Unit
    } finally {
      handlerFiber.interrupt(InterruptCause.Cancelled(Some("test cleanup"))).attempt.unsafeRunSync(): Unit
      serverFiber.interrupt(InterruptCause.Cancelled(Some("test cleanup"))).attempt.unsafeRunSync(): Unit
      channel.close()
      handlerFiber.await.attempt.unsafeRunSync(): Unit
      serverFiber.await.attempt.unsafeRunSync(): Unit
    }

    val written = parseFrames(channel.writtenBytes)
    val goawayIndex = written.indexWhere {
      case goaway: GoAwayFrame => goaway.errorCode == H2ErrorCode.ProtocolError.value
      case _ => false
    }
    assert(goawayIndex >= 0, s"expected GOAWAY(PROTOCOL_ERROR), got $written")
    val afterGoaway = written.drop(goawayIndex + 1)
    val postGoawayWindowUpdates = afterGoaway.collect { case update: WindowUpdateFrame => update }
    assert(
      postGoawayWindowUpdates.isEmpty,
      s"expected no WINDOW_UPDATE after GOAWAY, got $postGoawayWindowUpdates; all frames: $written"
    )
    assert(
      !afterGoaway.exists {
        case frame: HeadersFrame if frame.streamId == 1 => true
        case _ => false
      },
      s"expected no stream-1 response HEADERS after GOAWAY, got $afterGoaway; all frames: $written"
    )

    val recorded = observed.get()
    assert(
      recorded == "Unavailable" || recorded.startsWith("Unavailable|Failed("),
      s"unexpected trailer states: $recorded"
    )
    assert(!availableSeen.get(), "trailers must never expose Available")
    assert(!recorded.contains("Available"), s"trailers exposed fields: $recorded")
    assert(
      responseOutcome.get().startsWith("Failure"),
      s"expected handler response write rejection, got ${responseOutcome.get()}"
    )
  }
}
