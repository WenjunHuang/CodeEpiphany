package com.wenjunhuang.codeepiphany.utils.jcef

import cats.effect.{ IO, Resource }
import cats.syntax.all.*
import com.wenjunhuang.codeepiphany.services.http.HttpClientManager
import com.wenjunhuang.codeepiphany.services.webview.WebViewRemoteRequest
import com.wenjunhuang.codeepiphany.utils.extensions.*
import com.wenjunhuang.codeepiphany.utils.syntax.*
import fs2.concurrent.SignallingRef
import org.cef.browser.{ CefBrowser, CefFrame }
import org.cef.callback.CefCallback
import org.cef.handler.*
import org.cef.misc.{ BoolRef, IntRef, StringRef }
import org.cef.network.{ CefPostDataElement, CefRequest, CefResponse }
import org.http4s.{ Headers, Method, Request, Status }
import org.http4s.headers.{ `Content-Length`, `Content-Type` }
import org.typelevel.log4cats.{ Logger, LoggerFactory }

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.util as ju
import java.util.concurrent.ArrayBlockingQueue

object CefRemoteRequestHandler {

  def fromCallbacks(
    shouldIntercept: WebViewRemoteRequest => Boolean,
    rewriteRequest: WebViewRemoteRequest => IO[Request[IO]],
    onMainFrameLinkClick: String => Unit
  ): CefRequestHandlerAdapter =
    new CefRequestHandlerAdapter {
      override def onBeforeBrowse(
        browser: CefBrowser,
        frame: CefFrame,
        request: CefRequest,
        user_gesture: Boolean,
        is_redirect: Boolean
      ): Boolean = {
        if frame.isMain && user_gesture && !is_redirect then
          onMainFrameLinkClick(request.getURL)
          true
        else false
      }

      override def getResourceRequestHandler(
        browser: CefBrowser,
        frame: CefFrame,
        request: CefRequest,
        isNavigation: Boolean,
        isDownload: Boolean,
        requestInitiator: String,
        disableDefaultHandling: BoolRef
      ): CefResourceRequestHandler = {
        toWebViewRemoteRequest(frame, request, includeBody = false) match {
          case Right(remoteRequest) if shouldIntercept(remoteRequest) =>
            createResourceRequestHandler(rewriteRequest)
          case _ =>
            null
        }
      }
    }

  private def toWebViewRemoteRequest(
    frame: CefFrame,
    request: CefRequest,
    includeBody: Boolean
  ): Either[Throwable, WebViewRemoteRequest] =
    Method.fromString(request.getMethod).map { method =>
      val body =
        if !includeBody then Array.emptyByteArray
        else
          request.getPostData match {
            case null => Array.emptyByteArray
            case postData =>
              val bodyVector = new ju.Vector[CefPostDataElement](postData.getElementCount)
              postData.getElements(bodyVector)
              val output = new ByteArrayOutputStream()
              bodyVector.forEach { elem =>
                val buf = Array.ofDim[Byte](elem.getBytesCount)
                elem.getBytes(buf.length, buf)
                output.write(buf)
              }
              output.toByteArray
          }

      WebViewRemoteRequest(
        method = method,
        url = request.getURL,
        headers = request.headers,
        body = body,
        isMainFrame = frame != null && frame.isMain
      )
    }

  private def createResourceRequestHandler(
    rewriteRequest: WebViewRemoteRequest => IO[Request[IO]]
  ): CefResourceRequestHandler =
    new CefResourceRequestHandlerAdapter {
      override def getResourceHandler(browser: CefBrowser, frame: CefFrame, request: CefRequest): CefResourceHandler = {
        new CefResourceHandlerAdapter {
          @volatile
          var headers: Headers = Headers.empty
          @volatile
          private var status: Status = Status.Ok
          @volatile
          private var done: Boolean = false
          @volatile
          private var readResponseCallback: Option[CefCallback] = None

          private val signal: SignallingRef[IO, Boolean] = SignallingRef[IO, Boolean](false).unsafeRunSync()

          private val queue: ArrayBlockingQueue[ByteBuffer] = ju.concurrent.ArrayBlockingQueue[ByteBuffer](10)

          private val myLogger: Logger[IO] = LoggerFactory.getLogger[IO]

          override def processRequest(request: CefRequest, callback: CefCallback): Boolean =
            toWebViewRemoteRequest(frame, request, includeBody = true) match {
              case Left(_) =>
                callback.cancel()
                false
              case Right(remoteRequest) =>
                rewriteRequest(remoteRequest)
                  .flatMap { h4sRequest =>
                    HttpClientManager.getClient.use { client =>
                      client
                        .stream(h4sRequest)
                        .map { response =>
                          headers = response.headers
                          status = response.status
                          callback.Continue()
                          response
                        }
                        .flatMap(response => response.body.chunkMin(4086))
                        .evalTap(chunk =>
                          IO.blocking {
                            val buffer = chunk.toByteBuffer
                            queue.put(buffer)

                            readResponseCallback.foreach(_.Continue())
                            readResponseCallback = None
                          }
                        )
                        .interruptWhen(signal)
                        .onFinalizeCaseWeak { existCase =>
                          done = true
                          val pendingCallback = readResponseCallback
                          readResponseCallback = None
                          existCase match {
                            case Resource.ExitCase.Canceled =>
                              pendingCallback.foreach(_.cancel())
                              myLogger.info(s"Request ${remoteRequest.method.name} ${remoteRequest.url} is cancelled")
                            case Resource.ExitCase.Errored(e) =>
                              pendingCallback.foreach(_.cancel())
                              myLogger.warn(e)(s"Failed to process ${remoteRequest.method.name} ${remoteRequest.url}")
                            case Resource.ExitCase.Succeeded =>
                              pendingCallback.foreach(_.Continue())
                              myLogger.info(s"Request ${remoteRequest.method.name} ${remoteRequest.url} is completed")
                          }
                        }
                        .compile
                        .drain
                    }
                  }
                  .handleErrorWith(e =>
                    myLogger.warn(e)("Failed to process request") *>
                      IO.delay(callback.cancel())
                  )
                  .unsafeRunAndForget()

                true
            }

          override def cancel(): Unit =
            signal.set(true).unsafeRunAndForget()

          override def getResponseHeaders(
            response: CefResponse,
            responseLength: IntRef,
            redirectUrl: StringRef
          ): Unit = {
            response.setStatus(status.code)
            headers.headers.map(h => (h.name.toString, h.value)).toMap.foreach { case (k, v) =>
              if k.toLowerCase != "content-security-policy" then response.setHeaderByName(k, v, true)
            }
            response.setMimeType(headers.get[`Content-Type`].map(_._1.show).getOrElse("text/html"))
            responseLength.set(headers.get[`Content-Length`].map(_.length).getOrElse(-1L).toInt)
          }

          override def readResponse(
            dataOut: Array[Byte],
            bytesToRead: Int,
            bytesRead: IntRef,
            callback: CefCallback
          ): Boolean =
            queue.peek() match {
              case null =>
                bytesRead.set(0)
                if done then false
                else {
                  readResponseCallback = Some(callback)
                  true
                }
              case head =>
                val toRead = math.min(head.remaining(), bytesToRead)
                head.get(dataOut, 0, toRead)
                bytesRead.set(toRead)
                if head.remaining() == 0 then queue.poll()

                true
            }
        }
      }
    }
}
