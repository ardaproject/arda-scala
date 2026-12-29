package org.ardaproject.eru.http.client

import scala.concurrent.duration.*

import org.ardaproject.eru.http.TlsConfig

/** Configuration for WebSocket client connections.
  *
  * @param connectTimeout
  *   Timeout for establishing the TCP connection (default 30 seconds). Must be positive and finite;
  *   zero, negative, and non-finite durations throw `IllegalArgumentException` at construction.
  * @param handshakeTimeout
  *   Timeout for completing the WebSocket handshake (upgrade request/response; default 30 seconds).
  *   Must be positive and finite; zero, negative, and non-finite durations throw
  *   `IllegalArgumentException` at construction.
  * @param maxMessageSize
  *   Maximum size of incoming messages (to prevent memory exhaustion)
  * @param maxFrameSize
  *   Maximum size of outgoing frame payloads (0 for no fragmentation)
  * @param tlsConfig
  *   TLS configuration for wss:// connections (uses system default if None)
  * @param subprotocols
  *   List of subprotocols to request (in order of preference)
  */
final case class WebSocketClientConfig(
  connectTimeout: Duration = 30.seconds,
  handshakeTimeout: Duration = 30.seconds,
  maxMessageSize: Long = 10 * 1024 * 1024,
  maxFrameSize: Int = 0,
  tlsConfig: Option[TlsConfig] = None,
  subprotocols: List[String] = Nil
) {
  require(
    connectTimeout.isFinite && connectTimeout > Duration.Zero,
    s"connectTimeout must be a positive finite duration, got $connectTimeout"
  )
  require(
    handshakeTimeout.isFinite && handshakeTimeout > Duration.Zero,
    s"handshakeTimeout must be a positive finite duration, got $handshakeTimeout"
  )
}

object WebSocketClientConfig {

  /** Default WebSocket client configuration.
    */
  val default: WebSocketClientConfig = WebSocketClientConfig()

  /** Configuration for high-throughput scenarios with large messages.
    */
  val highThroughput: WebSocketClientConfig = WebSocketClientConfig(
    maxMessageSize = 100 * 1024 * 1024,
    maxFrameSize = 64 * 1024
  )
}
