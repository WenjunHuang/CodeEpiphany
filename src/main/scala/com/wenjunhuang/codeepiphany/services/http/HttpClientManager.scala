package com.wenjunhuang.codeepiphany.services.http

import cats.effect.{ IO, Resource }
import java.net.HttpCookie
import okhttp3.OkHttpClient
import org.http4s.HttpApp
import org.http4s.client.Client
import org.typelevel.ci.CIString
import scala.annotation.static

import com.wenjunhuang.codeepiphany.model.CodeDojo

type CookieJar = Map[CodeDojo, Map[CIString, HttpCookie]]

trait HttpClientManager extends CookieStore {
  def getClient: Resource[IO, Client[IO]]
}

private[http] final class MiddlewareHttpClientManager(
  clientResource: Resource[IO, Client[IO]],
  directCookieStore: CookieStore,
  middlewareCookieStore: CookieStore,
  maxRedirects: Int = CookieRedirectMiddleware.DefaultMaxRedirects
) extends HttpClientManager {
  require(maxRedirects >= 0, s"maxRedirects must be non-negative, got $maxRedirects")

  private val wrappedClientResource: Resource[IO, Client[IO]] =
    clientResource.map(CookieRedirectMiddleware(middlewareCookieStore, maxRedirects))

  override def getClient: Resource[IO, Client[IO]] =
    wrappedClientResource

  override def updateCookiesForHost(host: CIString, cookies: List[HttpCookie]): IO[Unit] =
    directCookieStore.updateCookiesForHost(host, cookies)

  override def getCookiesForHost(host: CIString): IO[List[HttpCookie]] =
    directCookieStore.getCookiesForHost(host)

  override def findCookieForHost(host: CIString, cookieName: CIString): IO[Option[HttpCookie]] =
    directCookieStore.findCookieForHost(host, cookieName)

  override def clearCookiesForHost(host: CIString): IO[Unit] =
    directCookieStore.clearCookiesForHost(host)
}

object HttpClientManager extends HttpClientManager {
  private lazy val defaultManager: IntelliJHttpClientFactory.ProductionHttpClientManager =
    IntelliJHttpClientFactory.create()

  override def getClient: Resource[IO, Client[IO]] =
    defaultManager.getClient

  override def updateCookiesForHost(host: CIString, cookies: List[HttpCookie]): IO[Unit] =
    defaultManager.updateCookiesForHost(host, cookies)

  override def getCookiesForHost(host: CIString): IO[List[HttpCookie]] =
    defaultManager.getCookiesForHost(host)

  override def findCookieForHost(host: CIString, cookieName: CIString): IO[Option[HttpCookie]] =
    defaultManager.findCookieForHost(host, cookieName)

  override def clearCookiesForHost(host: CIString): IO[Unit] =
    defaultManager.clearCookiesForHost(host)

  @static
  def getHttpClient: OkHttpClient =
    defaultManager.okHttpClient

  /** Creates an [[HttpClientManager]] wrapping any http4s [[Client]] resource and [[CookieStore]]
    * with [[CookieRedirectMiddleware]].
    */
  def make(
    clientResource: Resource[IO, Client[IO]],
    cookieStore: CookieStore,
    maxRedirects: Int = CookieRedirectMiddleware.DefaultMaxRedirects
  ): HttpClientManager =
    new MiddlewareHttpClientManager(
      clientResource = clientResource,
      directCookieStore = cookieStore,
      middlewareCookieStore = cookieStore,
      maxRedirects = maxRedirects
    )

  /** Creates an [[HttpClientManager]] backed by a pure http4s [[Client]] and [[CookieStore]]. */
  def fromClient(
    client: Client[IO],
    cookieStore: CookieStore,
    maxRedirects: Int = CookieRedirectMiddleware.DefaultMaxRedirects
  ): HttpClientManager =
    make(Resource.pure(client), cookieStore, maxRedirects)

  /** Creates an [[HttpClientManager]] backed by an in-process http4s [[HttpApp]] and [[CookieStore]]. */
  def fromHttpApp(
    httpApp: HttpApp[IO],
    cookieStore: CookieStore,
    maxRedirects: Int = CookieRedirectMiddleware.DefaultMaxRedirects
  ): HttpClientManager =
    fromClient(Client.fromHttpApp(httpApp), cookieStore, maxRedirects)

  /** Creates an [[HttpClientManager]] backed by an in-process http4s [[HttpApp]] and a fresh
    * in-memory [[CookieStore]].
    */
  def inMemory(
    httpApp: HttpApp[IO],
    initialCookies: Map[CIString, List[HttpCookie]] = Map.empty,
    maxRedirects: Int = CookieRedirectMiddleware.DefaultMaxRedirects
  ): IO[HttpClientManager] =
    CookieStore.inMemory(initialCookies).map(fromHttpApp(httpApp, _, maxRedirects))
}
