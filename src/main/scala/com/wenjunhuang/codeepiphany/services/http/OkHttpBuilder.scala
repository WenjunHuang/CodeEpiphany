package com.wenjunhuang.codeepiphany.services.http

import cats.effect.{ IO, Resource }
import cats.effect.std.Dispatcher
import cats.syntax.all.*
import fs2.io.readInputStream
import java.io.IOException
import okhttp3.{
  Call,
  Callback,
  Headers as OKHeaders,
  MediaType as OKMediaType,
  OkHttpClient,
  Protocol,
  Request as OKRequest,
  RequestBody,
  Response as OKResponse
}
import okio.BufferedSink
import org.http4s.{ Headers, HttpVersion, Method, Request, Response, Status }
import org.http4s.client.Client
import org.http4s.headers.`Content-Type`
import org.typelevel.log4cats.{ Logger, LoggerFactory }
import scala.jdk.CollectionConverters.*

import com.wenjunhuang.codeepiphany.services.http.OkHttpBuilder.*

/** A builder for [[org.http4s.client.Client]] with an OkHttp backend.
  *
  * This module handles pure HTTP transport between http4s and OkHttp; cookie management and
  * bounded redirect following are layered outside via [[CookieRedirectMiddleware]].
  *
  * @param okHttpClient
  *   the underlying OkHttp client.
  */
sealed abstract class OkHttpBuilder private (
  val okHttpClient: OkHttpClient,
  private val logger: Logger[IO]
) {
  def resource: Resource[IO, Client[IO]] =
    Dispatcher.parallel[IO].map(dispatcher => Client[IO](run(dispatcher)))

  private def run(dispatcher: Dispatcher[IO])(req: Request[IO]): Resource[IO, Response[IO]] =
    Resource.suspend {
      IO.async[Resource[IO, Response[IO]]] { cb =>
        IO.delay {
          val call = okHttpClient.newCall(toOkHttpRequest(req, dispatcher))
          call.enqueue(handler(cb))
          Some(IO.delay(call.cancel()).void)
        }
      }.onError(e => logger.warn(e)("Error in OkHttp callback"))
    }

  private def handler(cb: Result => Unit): Callback =
    new Callback {
      override def onFailure(call: Call, e: IOException): Unit =
        if !call.isCanceled then cb(Left(e))

      override def onResponse(call: Call, response: OKResponse): Unit =
        if call.isCanceled then
          try response.close()
          catch { case _: Throwable => () }
        else
          val protocol = response.protocol() match {
            case Protocol.HTTP_2   => HttpVersion.`HTTP/2`
            case Protocol.HTTP_1_1 => HttpVersion.`HTTP/1.1`
            case Protocol.HTTP_1_0 => HttpVersion.`HTTP/1.0`
            case _                 => HttpVersion.`HTTP/1.1`
          }
          val result = Status
            .fromInt(response.code())
            .map { status =>
              val body = readInputStream(IO.delay(response.body.byteStream()), 1024, closeAfterUse = false)

              val okhttpResponseDisposer = IO.delay {
                try response.close()
                catch { case _: Throwable => () }
              } *> logger.trace("Response was closed after resource use")

              Resource.make(
                IO.pure(Response[IO](status = status, headers = getHeaders(response), httpVersion = protocol, body = body))
              )(_ => okhttpResponseDisposer)
            }
            .leftMap { t =>
              try response.close()
              catch { case _: Throwable => () }
              t
            }
          cb(result)
    }

  private def getHeaders(response: OKResponse): Headers =
    Headers(response.headers().names().asScala.toList.flatMap { name =>
      response.headers().values(name).asScala.map(name -> _)
    })

  private def toOkHttpRequest(req: Request[IO], dispatcher: Dispatcher[IO]): OKRequest = {
    val body = req match {
      // For GET and HEAD, OkHttp expects a null RequestBody.
      case _ if req.method == Method.GET || req.method == Method.HEAD => null
      case _ if req.isChunked || req.contentLength.isDefined =>
        new RequestBody {
          override def contentType(): OKMediaType =
            req.contentType.map(c => OKMediaType.parse(`Content-Type`.headerInstance.value(c))).orNull

          // OkHttp defaults to Transfer-Encoding: chunked unless contentLength is explicitly provided.
          override def contentLength(): Long = req.contentLength.getOrElse(-1L)

          override def writeTo(sink: BufferedSink): Unit =
            // Must complete synchronously inside writeTo or chunks get silently dropped.
            dispatcher.unsafeRunSync(
              req.body.chunks
                .map(_.toArray)
                .scan(sink) { (oldSink, bytes) =>
                  oldSink.write(bytes)
                }
                .compile
                .drain
            )
        }
      case _ =>
        new RequestBody {
          override def contentType(): OKMediaType        = null
          override def writeTo(sink: BufferedSink): Unit = ()
        }
    }

    val headersBuilder = new OKHeaders.Builder()
    req.headers.headers.foreach(h => headersBuilder.add(h.name.toString, h.value))

    new OKRequest.Builder()
      .headers(headersBuilder.build())
      .method(req.method.toString(), body)
      .url(req.uri.toString())
      .build()
  }
}

/** Builder for a [[org.http4s.client.Client]] with an OkHttp backend. */
object OkHttpBuilder {
  def fromUnmanaged(okHttpClient: OkHttpClient)(using loggerFactory: LoggerFactory[IO]): OkHttpBuilder =
    new OkHttpBuilder(okHttpClient, loggerFactory.getLoggerFromName(classOf[OkHttpBuilder].getName)) {}

  private type Result = Either[Throwable, Resource[IO, Response[IO]]]
}
