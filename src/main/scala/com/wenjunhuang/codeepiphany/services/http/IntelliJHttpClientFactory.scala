package com.wenjunhuang.codeepiphany.services.http

import cats.effect.{ IO, Resource }
import cats.syntax.all.*
import java.net.HttpCookie
import java.security.cert.X509Certificate
import javax.net.ssl.{ SSLContext, TrustManager, X509TrustManager }
import okhttp3.*
import org.http4s.client.Client
import org.typelevel.ci.CIString
import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*
import scala.util.boundary

import com.intellij.openapi.util.io.FileUtil

import com.wenjunhuang.codeepiphany.model.CodeDojo
import com.wenjunhuang.codeepiphany.services.AuthService
import com.wenjunhuang.codeepiphany.utils.CompatibleUtils
import com.wenjunhuang.codeepiphany.utils.syntax.*

/** Plugin composition root isolating OkHttp transport, IntelliJ proxy integration,
  * IntelliJ compute dispatcher, and PasswordSafe-backed response cookie persistence.
  */
private[http] object IntelliJHttpClientFactory {
  private val DefaultUserAgent: String =
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36 Edg/131.0.0.0"

  final class ProductionHttpClientManager private[http] (
    private val inMemoryCookieStore: CookieStore,
    private val okHttpClientFactory: () => OkHttpClient,
    private val persistCookies: (CIString, List[HttpCookie]) => IO[Unit]
  ) extends HttpClientManager {
    lazy val okHttpClient: OkHttpClient = okHttpClientFactory()

    private val persistingCookieStore: CookieStore =
      CookieStore.withPersistence(inMemoryCookieStore, persistCookies)

    private val rawClientResource: Resource[IO, Client[IO]] =
      Resource
        .eval(IO.delay(okHttpClient))
        .flatMap(client => OkHttpBuilder.fromUnmanaged(client).resource)

    private val middlewareManager: HttpClientManager =
      new MiddlewareHttpClientManager(
        clientResource = rawClientResource,
        directCookieStore = inMemoryCookieStore,
        middlewareCookieStore = persistingCookieStore
      )

    override def getClient: Resource[IO, Client[IO]] =
      middlewareManager.getClient

    override def updateCookiesForHost(host: CIString, cookies: List[HttpCookie]): IO[Unit] =
      middlewareManager.updateCookiesForHost(host, cookies)

    override def getCookiesForHost(host: CIString): IO[List[HttpCookie]] =
      middlewareManager.getCookiesForHost(host)

    override def findCookieForHost(host: CIString, cookieName: CIString): IO[Option[HttpCookie]] =
      middlewareManager.findCookieForHost(host, cookieName)

    override def clearCookiesForHost(host: CIString): IO[Unit] =
      middlewareManager.clearCookiesForHost(host)
  }

  def create(): ProductionHttpClientManager =
    new ProductionHttpClientManager(
      inMemoryCookieStore = CookieStore.unsafeInMemoryDojoScoped(),
      okHttpClientFactory = () => makeDefaultHttpClient(10.seconds, 10.seconds, 10.seconds),
      persistCookies = (host, cookies) =>
        CodeDojo.fromCIHostname(host).traverse_(AuthService.saveAuthentication(_, cookies))
    )

  private val trustAllManager = new X509TrustManager {
    override def checkClientTrusted(x509Certificates: Array[X509Certificate], s: String): Unit = {}

    override def checkServerTrusted(x509Certificates: Array[X509Certificate], s: String): Unit = {}

    override def getAcceptedIssuers: Array[X509Certificate] = Array.empty
  }

  private def makeDefaultHttpClient(
    connectionTimeout: FiniteDuration,
    writeTimeout: FiniteDuration,
    readTimeout: FiniteDuration
  ): OkHttpClient = {
    java.util.logging.Logger.getLogger(classOf[OkHttpClient].getName).setLevel(java.util.logging.Level.FINE)
    val sslContext = SSLContext.getInstance("SSL")
    sslContext.init(null, Array[TrustManager](trustAllManager), new java.security.SecureRandom())
    val sslSocketFactory = sslContext.getSocketFactory

    OkHttpClient
      .Builder()
      .dispatcher(Dispatcher(intellijComputeContext))
      .followRedirects(false)
      .followSslRedirects(false)
      .cache(Cache(FileUtil.createTempDirectory("ce", "okhttp", true), 10L * 1024L * 1024L))
      .connectTimeout(connectionTimeout.toMillis, java.util.concurrent.TimeUnit.MILLISECONDS)
      .writeTimeout(writeTimeout.toMillis, java.util.concurrent.TimeUnit.MILLISECONDS)
      .readTimeout(readTimeout.toMillis, java.util.concurrent.TimeUnit.MILLISECONDS)
      .sslSocketFactory(sslSocketFactory, trustAllManager)
      .hostnameVerifier((_, _) => true)
      .proxySelector(CompatibleUtils.getIdeaProxySelector)
      .proxyAuthenticator((_: Route, response: Response) => {
        CompatibleUtils.getIdeaProxyPasswordAuthentication(response.request().url().url()) match
          case null => null
          case authentication =>
            boundary:
              for challenge <- response.challenges().asScala do
                if challenge.scheme().equalsIgnoreCase("OkHttp-Preemptive") then
                  boundary.break(
                    response
                      .request()
                      .newBuilder()
                      .header(
                        "Proxy-Authorization",
                        Credentials.basic(authentication.getUserName, String(authentication.getPassword))
                      )
                      .build()
                  )
              null
      })
      .addInterceptor((chain: Interceptor.Chain) => {
        chain.proceed(
          chain
            .request()
            .newBuilder()
            .header("User-Agent", DefaultUserAgent)
            .build()
        )
      })
      .build()
  }
}
