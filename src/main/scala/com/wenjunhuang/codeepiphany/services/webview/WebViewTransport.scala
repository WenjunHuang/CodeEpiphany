package com.wenjunhuang.codeepiphany.services.webview

import cats.effect.IO
import io.circe.{ Decoder, Encoder }
import io.circe.generic.semiauto.{ deriveDecoder, deriveEncoder }
import org.http4s.{ Headers, Method, Request }

import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.{ AtomicBoolean, AtomicInteger, AtomicReference }
import scala.jdk.CollectionConverters.*

final case class WebViewViewerState(
  zoom: Double = 100.0,
  canZoomIn: Boolean = true,
  canZoomOut: Boolean = true
)

object WebViewViewerState {
  given Decoder[WebViewViewerState] = deriveDecoder[WebViewViewerState]
  given Encoder[WebViewViewerState] = deriveEncoder[WebViewViewerState]
}

final case class WebViewRouteResponse(
  status: Int,
  contentType: String,
  body: Array[Byte]
) {
  def bodyAsUtf8: String = new String(body, StandardCharsets.UTF_8)
}

object WebViewRouteResponse {
  def ok(contentType: String, body: Array[Byte]): WebViewRouteResponse =
    WebViewRouteResponse(200, contentType, body)

  def okUtf8(contentType: String, text: String): WebViewRouteResponse =
    WebViewRouteResponse(200, contentType, text.getBytes(StandardCharsets.UTF_8))

  def notFound(message: String = "Resource not found"): WebViewRouteResponse =
    WebViewRouteResponse(404, "text/plain; charset=UTF-8", message.getBytes(StandardCharsets.UTF_8))

  def internalError(message: String = "Internal Server Error"): WebViewRouteResponse =
    WebViewRouteResponse(500, "text/plain; charset=UTF-8", message.getBytes(StandardCharsets.UTF_8))
}

final case class WebViewRemoteRequest(
  method: Method,
  url: String,
  headers: Headers = Headers.empty,
  body: Array[Byte] = Array.emptyByteArray,
  isMainFrame: Boolean = false
)

final case class WebViewTransportCallbacks(
  handleRoute: String => WebViewRouteResponse,
  shouldInterceptRemote: WebViewRemoteRequest => Boolean,
  rewriteRemoteRequest: WebViewRemoteRequest => IO[Request[IO]],
  onLinkClicked: String => Unit,
  onViewerStateChanged: WebViewViewerState => Unit
)

/** Cross-process seam separating the WebView document host from the underlying browser/HTTP transport. */
trait WebViewTransport {
  def start(callbacks: WebViewTransportCallbacks): Unit
  def loadPath(indexPath: String): Unit
  def executeScript(script: String): Unit
  def performCopy(): Unit
  def dispose(): Unit
}

/** Pure in-memory WebView transport adapter for deterministic offline verification without Chromium
  * or local socket binding.
  */
final class InMemoryWebViewTransport extends WebViewTransport {
  private val callbacksRef    = new AtomicReference[Option[WebViewTransportCallbacks]](None)
  private val startedFlag     = new AtomicBoolean(false)
  private val disposedFlag    = new AtomicBoolean(false)
  private val copyCounter     = new AtomicInteger(0)
  private val loadedPathsQ    = new ConcurrentLinkedQueue[String]()
  private val executedScriptQ = new ConcurrentLinkedQueue[String]()

  override def start(callbacks: WebViewTransportCallbacks): Unit = {
    if startedFlag.compareAndSet(false, true) then callbacksRef.set(Some(callbacks))
  }

  override def loadPath(indexPath: String): Unit = {
    requireStarted()
    loadedPathsQ.add(indexPath)
  }

  override def executeScript(script: String): Unit = {
    requireStarted()
    executedScriptQ.add(script)
  }

  override def performCopy(): Unit = {
    requireStarted()
    copyCounter.incrementAndGet()
  }

  override def dispose(): Unit = {
    disposedFlag.set(true)
    callbacksRef.set(None)
  }

  def isStarted: Boolean  = startedFlag.get()
  def isDisposed: Boolean = disposedFlag.get()
  def copyCount: Int      = copyCounter.get()

  def loadedPaths: List[String]     = loadedPathsQ.asScala.toList
  def executedScripts: List[String] = executedScriptQ.asScala.toList

  def fetchRoute(path: String): WebViewRouteResponse =
    requireCallbacks().handleRoute(path)

  def sendRemoteRequest(request: WebViewRemoteRequest): IO[Option[Request[IO]]] = {
    val callbacks = requireCallbacks()
    if callbacks.shouldInterceptRemote(request) then callbacks.rewriteRemoteRequest(request).map(Some(_))
    else IO.pure(None)
  }

  def simulateLinkClick(url: String): Unit =
    requireCallbacks().onLinkClicked(url)

  def simulateViewerState(state: WebViewViewerState): Unit =
    requireCallbacks().onViewerStateChanged(state)

  private def requireStarted(): Unit =
    if !startedFlag.get() then
      throw new IllegalStateException("WebViewTransport has not been started")

  private def requireCallbacks(): WebViewTransportCallbacks = {
    requireStarted()
    callbacksRef
      .get()
      .getOrElse(throw new IllegalStateException("WebViewTransport has been disposed"))
  }
}
