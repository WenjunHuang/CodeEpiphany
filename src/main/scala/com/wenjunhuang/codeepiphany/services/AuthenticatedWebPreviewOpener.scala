package com.wenjunhuang.codeepiphany.services

import cats.effect.IO
import com.wenjunhuang.codeepiphany.model.CodeDojo
import com.wenjunhuang.codeepiphany.services.http.CookieStore
import org.typelevel.ci.CIString

import java.net.HttpCookie

final case class WebPreviewRequest(
  url: String,
  host: CIString,
  title: String
)

final case class AuthenticatedWebPreview(
  url: String,
  domain: String,
  cookies: List[HttpCookie],
  title: String
)

trait WebPreviewLauncher {
  def open(preview: AuthenticatedWebPreview): IO[Unit]
}

final class AuthenticatedWebPreviewOpener(
  cookieStore: CookieStore,
  launcher: WebPreviewLauncher
) {
  def open(request: WebPreviewRequest): IO[AuthenticatedWebPreview] =
    for {
      cookies <- cookieStore.getCookiesForHost(request.host)
      preview = AuthenticatedWebPreview(
        url = request.url,
        domain = request.host.toString,
        cookies = cookies,
        title = request.title
      )
      _ <- launcher.open(preview)
    } yield preview

  def open(dojo: CodeDojo, url: String, title: String): IO[AuthenticatedWebPreview] =
    open(WebPreviewRequest(url = url, host = dojo.domain, title = title))
}
