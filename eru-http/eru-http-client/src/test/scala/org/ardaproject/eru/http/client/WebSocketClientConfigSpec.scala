package org.ardaproject.eru.http.client

import munit.FunSuite

import scala.concurrent.duration.*

class WebSocketClientConfigSpec extends FunSuite {

  test("WebSocketClientConfig - default timeouts") {
    val config = WebSocketClientConfig.default

    assertEquals(config.connectTimeout, 30.seconds)
    assertEquals(config.handshakeTimeout, 30.seconds)
  }

  test("WebSocketClientConfig - highThroughput keeps default timeouts") {
    val config = WebSocketClientConfig.highThroughput

    assertEquals(config.connectTimeout, 30.seconds)
    assertEquals(config.handshakeTimeout, 30.seconds)
    assertEquals(config.maxMessageSize, 100L * 1024 * 1024)
    assertEquals(config.maxFrameSize, 64 * 1024)
  }

  test("WebSocketClientConfig - timeouts accept positive finite values") {
    List(1.millis, 200.millis, 15.seconds, 60.seconds).foreach { value =>
      val constructed = WebSocketClientConfig(connectTimeout = value, handshakeTimeout = value)
      assertEquals(constructed.connectTimeout, value)
      assertEquals(constructed.handshakeTimeout, value)

      val copiedConnect = WebSocketClientConfig.default.copy(connectTimeout = value)
      assertEquals(copiedConnect.connectTimeout, value)

      val copiedHandshake = WebSocketClientConfig.default.copy(handshakeTimeout = value)
      assertEquals(copiedHandshake.handshakeTimeout, value)
    }
  }

  test("WebSocketClientConfig - connectTimeout rejects zero, negative, and infinite values") {
    List(0.seconds, 0.millis, (-1).millis, (-100).millis, Duration.Inf, Duration.MinusInf).foreach { value =>
      val error = intercept[IllegalArgumentException] {
        WebSocketClientConfig.default.copy(connectTimeout = value)
      }
      assert(error.getMessage.contains("connectTimeout must be a positive finite duration"), error.getMessage)
      assert(error.getMessage.contains(value.toString), error.getMessage)
    }
  }

  test("WebSocketClientConfig - handshakeTimeout rejects zero, negative, and infinite values") {
    List(0.seconds, 0.millis, (-1).millis, (-100).millis, Duration.Inf, Duration.MinusInf).foreach { value =>
      val error = intercept[IllegalArgumentException] {
        WebSocketClientConfig.default.copy(handshakeTimeout = value)
      }
      assert(error.getMessage.contains("handshakeTimeout must be a positive finite duration"), error.getMessage)
      assert(error.getMessage.contains(value.toString), error.getMessage)
    }
  }
}
