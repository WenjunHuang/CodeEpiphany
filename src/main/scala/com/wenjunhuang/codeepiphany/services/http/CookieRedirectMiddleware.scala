package com.wenjunhuang.codeepiphany.services.http

import cats.data.NonEmptyList
import cats.effect.{ IO, Resource }
import java.net.HttpCookie
import org.http4s.{ EmptyBody, Method, Request, RequestCookie, Response, Status, Uri }
import org.http4s.client.Client
import org.http4s.headers.Cookie
import org.typelevel.ci.CIString

final case class TooManyRedirectsException(
  maxRedirects: Int,
  requestUri: Uri,
  redirectLocation: Uri
) extends RuntimeException(
      s"Exceeded maximum redirect limit ($maxRedirects) while following redirect from $requestUri to $redirectLocation"
    )

/** Pure http4s client middleware owning request cookie injection, response Set-Cookie capture,
  * and bounded 3xx redirect following with safe missing-Location handling.
  */
object CookieRedirectMiddleware {
  val DefaultMaxRedirects: Int = 10

  private val RedirectStatuses: Set[Status] = Set(
    Status.MovedPermanently,  // 301
    Status.Found,             // 302
    Status.SeeOther,          // 303
    Status.TemporaryRedirect, // 307
    Status.PermanentRedirect  // 308
  )

  private val CookieHeaderName: CIString             = CIString("Cookie")
  private val HostHeaderName: CIString               = CIString("Host")
  private val LocationHeaderName: CIString           = CIString("Location")
  private val AuthorizationHeaderName: CIString      = CIString("Authorization")
  private val ProxyAuthorizationHeaderName: CIString = CIString("Proxy-Authorization")

  private val BodyHeadersToDropOnMethodChange: Set[CIString] = Set(
    CIString("Content-Type"),
    CIString("Content-Length"),
    CIString("Content-Encoding"),
    CIString("Content-Language"),
    CIString("Content-Location"),
    CIString("Content-Range"),
    CIString("Transfer-Encoding"),
    CIString("Trailer")
  )

  private enum RedirectAction {
    case Return
    case Follow(nextRequest: Request[IO])
    case LimitExceeded(targetUri: Uri)
  }

  def apply(
    cookieStore: CookieStore,
    maxRedirects: Int = DefaultMaxRedirects
  )(client: Client[IO]): Client[IO] = {
    require(maxRedirects >= 0, s"maxRedirects must be non-negative, got $maxRedirects")

    Client[IO] { initialReq =>
      Resource.applyFull[IO, Response[IO]] { poll =>
        def loop(baseReq: Request[IO], redirectCount: Int): IO[(Response[IO], Resource.ExitCase => IO[Unit])] =
          poll(injectCookies(baseReq, cookieStore)).flatMap { reqWithCookies =>
            poll(client.run(reqWithCookies).allocatedCase).flatMap { case (response, release) =>
              poll(captureCookies(reqWithCookies.uri, response, cookieStore))
                .onCancel(release(Resource.ExitCase.Canceled))
                .onError(err => release(Resource.ExitCase.Errored(err)))
                .flatMap { _ =>
                  decideNextStep(baseReq, response, redirectCount, maxRedirects) match {
                    case RedirectAction.Return =>
                      IO.pure((response, release))
                    case RedirectAction.LimitExceeded(targetUri) =>
                      val err = TooManyRedirectsException(maxRedirects, baseReq.uri, targetUri)
                      IO.raiseError(err).guarantee(release(Resource.ExitCase.Errored(err)))
                    case RedirectAction.Follow(nextReq) =>
                      // Release the intermediate 3xx response before following the next hop.
                      release(Resource.ExitCase.Succeeded) *> loop(nextReq, redirectCount + 1)
                  }
                }
            }
          }

        loop(initialReq, 0)
      }
    }
  }

  private def injectCookies(req: Request[IO], cookieStore: CookieStore): IO[Request[IO]] =
    req.uri.host match {
      case None => IO.pure(req)
      case Some(host) =>
        cookieStore.getCookiesForHost(CIString(host.value)).map { storeCookies =>
          if storeCookies.isEmpty then req
          else
            val storeCookieNames = storeCookies.map(c => CIString(c.getName)).toSet
            val preservedCookies = req.cookies.filterNot(c => storeCookieNames.contains(CIString(c.name)))
            val mergedCookies =
              preservedCookies ++ storeCookies.map(c => RequestCookie(c.getName, c.getValue))
            NonEmptyList.fromList(mergedCookies).fold(req)(nel => req.putHeaders(Cookie(nel)))
        }
    }

  private def captureCookies(uri: Uri, response: Response[IO], cookieStore: CookieStore): IO[Unit] =
    uri.host match {
      case None => IO.unit
      case Some(host) =>
        val responseCookies = response.cookies
        if responseCookies.isEmpty then IO.unit
        else
          IO.delay(responseCookies.map(c => new HttpCookie(c.name, c.content)))
            .flatMap(cookieStore.updateCookiesForHost(CIString(host.value), _))
    }

  private def parseLocationUri(response: Response[IO]): Option[Uri] =
    response.headers
      .get(LocationHeaderName)
      .map(_.head.value.trim)
      .filter(_.nonEmpty)
      .flatMap(Uri.fromString(_).toOption)

  private def decideNextStep(
    baseReq: Request[IO],
    response: Response[IO],
    redirectCount: Int,
    maxRedirects: Int
  ): RedirectAction =
    if !RedirectStatuses.contains(response.status) then RedirectAction.Return
    else
      parseLocationUri(response) match {
        case None => RedirectAction.Return
        case Some(locationUri) =>
          val nextUri = baseReq.uri.resolve(locationUri)
          if redirectCount >= maxRedirects then RedirectAction.LimitExceeded(nextUri)
          else RedirectAction.Follow(buildRedirectRequest(baseReq, response.status, nextUri))
      }

  private def buildRedirectRequest(
    baseReq: Request[IO],
    status: Status,
    nextUri: Uri
  ): Request[IO] = {
    val preserveMethodAndBody =
      status == Status.TemporaryRedirect || status == Status.PermanentRedirect

    val (nextMethod, nextBody, headersBeforeSecurityStrip) =
      if preserveMethodAndBody then (baseReq.method, baseReq.body, baseReq.headers)
      else
        val method =
          if baseReq.method == Method.HEAD && status != Status.SeeOther then Method.HEAD
          else Method.GET
        val strippedPayloadAndRepresentation =
          baseReq.headers.transform(_.filterNot(h => BodyHeadersToDropOnMethodChange.contains(h.name)))
        (method, EmptyBody, strippedPayloadAndRepresentation)

    val crossOrigin = !isSameOrigin(baseReq.uri, nextUri)
    val sanitizedHeaders = headersBeforeSecurityStrip.transform(_.filterNot { header =>
      header.name == CookieHeaderName ||
      header.name == HostHeaderName ||
      (crossOrigin && (header.name == AuthorizationHeaderName || header.name == ProxyAuthorizationHeaderName))
    })

    Request[IO](
      method = nextMethod,
      uri = nextUri,
      httpVersion = baseReq.httpVersion,
      headers = sanitizedHeaders,
      body = nextBody
    )
  }

  private def normalizedPort(uri: Uri): Option[Int] =
    uri.authority.flatMap(_.port).orElse {
      uri.scheme.map(_.value.toLowerCase) match {
        case Some("http")  => Some(80)
        case Some("https") => Some(443)
        case _             => None
      }
    }

  private def isSameOrigin(from: Uri, to: Uri): Boolean =
    from.scheme.map(s => CIString(s.value)) == to.scheme.map(s => CIString(s.value)) &&
      from.host.map(h => CIString(h.value)) == to.host.map(h => CIString(h.value)) &&
      normalizedPort(from) == normalizedPort(to)
}
