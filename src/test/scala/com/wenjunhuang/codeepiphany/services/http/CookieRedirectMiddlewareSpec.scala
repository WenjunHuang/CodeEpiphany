package com.wenjunhuang.codeepiphany.services.http

import cats.effect.{ IO, Ref, Resource }
import cats.effect.testing.scalatest.AsyncIOSpec
import com.wenjunhuang.codeepiphany.model.CodeDojo
import java.net.HttpCookie
import org.http4s.{ AuthScheme, Credentials, Header, Headers, HttpRoutes, Method, Request, Response, ResponseCookie, Status, Uri, UrlForm }
import org.http4s.client.Client
import org.http4s.dsl.io.*
import org.http4s.headers.{ Authorization, `Content-Type`, Host, Location }
import org.http4s.implicits.*
import org.scalatest.OptionValues
import org.scalatest.freespec.AsyncFreeSpec
import org.scalatest.matchers.should.Matchers
import org.typelevel.ci.CIString

class CookieRedirectMiddlewareSpec extends AsyncFreeSpec with AsyncIOSpec with Matchers with OptionValues {

  "CookieRedirectMiddleware" - {

    "request cookie injection" - {
      "injects cookies for matching hosts and normalizes dojo subdomains" in {
        val routes = HttpRoutes.of[IO] { case req @ GET -> Root / "profile" =>
          val cookies = req.cookies.map(c => s"${c.name}=${c.content}").sorted.mkString(";")
          Ok(cookies)
        }

        for {
          store <- CookieStore.inMemory(
            Map(
              CodeDojo.LuoGu.domain -> List(new HttpCookie("_uid", "42"), new HttpCookie("C3VK", "abc")),
              CodeDojo.AtCoder.domain -> List(new HttpCookie("REVEL_SESSION", "secret-atcoder"))
            )
          )
          client = CookieRedirectMiddleware(store)(Client.fromHttpApp(routes.orNotFound))
          luoguSubdomainResp <- client.expect[String](uri"https://www.luogu.com.cn/profile")
          luoguApexResp      <- client.expect[String](uri"https://luogu.com.cn/profile")
          atCoderResp        <- client.expect[String](uri"https://atcoder.jp/profile")
          unrelatedHostResp  <- client.expect[String](uri"https://kenkoooo.com/profile")
        } yield {
          luoguSubdomainResp shouldBe "C3VK=abc;_uid=42"
          luoguApexResp shouldBe "C3VK=abc;_uid=42"
          atCoderResp shouldBe "REVEL_SESSION=secret-atcoder"
          unrelatedHostResp shouldBe ""
        }
      }

      "merges store cookies with caller-provided cookies without duplicating same-named cookies" in {
        val routes = HttpRoutes.of[IO] { case req @ GET -> Root / "echo" =>
          val cookies = req.cookies.map(c => s"${c.name}=${c.content}").sorted.mkString(";")
          Ok(cookies)
        }

        for {
          store <- CookieStore.inMemory(
            Map(CIString("example.com") -> List(new HttpCookie("session", "fresh"), new HttpCookie("csrf", "tok1")))
          )
          client = CookieRedirectMiddleware(store)(Client.fromHttpApp(routes.orNotFound))
          req = Request[IO](Method.GET, uri"https://example.com/echo")
            .addCookie("manual", "keep-me")
            .addCookie("SESSION", "stale")
          body <- client.expect[String](req)
        } yield {
          body shouldBe "csrf=tok1;manual=keep-me;session=fresh"
        }
      }

      "handles relative URIs without a host safely" in {
        val routes = HttpRoutes.of[IO] { case GET -> Root / "health" =>
          Ok("healthy").map(_.addCookie(ResponseCookie("ignored", "no-host")))
        }

        for {
          store <- CookieStore.inMemory
          client = CookieRedirectMiddleware(store)(Client.fromHttpApp(routes.orNotFound))
          body <- client.expect[String](Request[IO](Method.GET, uri"/health"))
        } yield {
          body shouldBe "healthy"
        }
      }
    }

    "response Set-Cookie capture and CookieStore behavior" - {
      "captures Set-Cookie headers, merges with existing cookies, and sends updated values on next request" in {
        val routes = HttpRoutes.of[IO] {
          case GET -> Root / "login" =>
            Ok("logged-in")
              .map(_.addCookie(ResponseCookie("session", "v1")))
              .map(_.addCookie(ResponseCookie("csrf", "token-a")))
          case GET -> Root / "refresh" =>
            Ok("refreshed")
              .map(_.addCookie(ResponseCookie("SESSION", "v2")))
          case req @ GET -> Root / "whoami" =>
            val cookies = req.cookies.map(c => s"${c.name}=${c.content}").sorted.mkString(";")
            Ok(cookies)
        }

        for {
          store <- CookieStore.inMemory
          client = CookieRedirectMiddleware(store)(Client.fromHttpApp(routes.orNotFound))
          _         <- client.expect[String](uri"https://example.com/login")
          after1    <- store.getCookiesForHost(CIString("example.com"))
          _         <- client.expect[String](uri"https://example.com/refresh")
          whoami    <- client.expect[String](uri"https://example.com/whoami")
          session   <- store.findCookieForHost(CIString("example.com"), CIString("session"))
          csrf      <- store.findCookieForHost(CIString("example.com"), CIString("CSRF"))
          _         <- store.clearCookiesForHost(CIString("example.com"))
          afterClr  <- store.getCookiesForHost(CIString("example.com"))
        } yield {
          after1.map(c => c.getName -> c.getValue).toMap shouldBe Map("session" -> "v1", "csrf" -> "token-a")
          whoami shouldBe "SESSION=v2;csrf=token-a"
          session.value.getValue shouldBe "v2"
          csrf.value.getValue shouldBe "token-a"
          afterClr shouldBe empty
        }
      }

      "captures Set-Cookie headers even on non-2xx responses" in {
        val routes = HttpRoutes.of[IO] { case GET -> Root / "challenge" =>
          Forbidden("verify").map(_.addCookie(ResponseCookie("cf_clearance", "xyz")))
        }

        for {
          store <- CookieStore.inMemory
          client = CookieRedirectMiddleware(store)(Client.fromHttpApp(routes.orNotFound))
          status <- client.status(Request[IO](Method.GET, uri"https://codeforces.com/challenge"))
          cookie <- store.findCookieForHost(CodeDojo.CodeForces.domain, CIString("cf_clearance"))
        } yield {
          status shouldBe Status.Forbidden
          cookie.value.getValue shouldBe "xyz"
        }
      }

      "persists merged cookies via CookieStore.withPersistence only when Set-Cookie updates occur" in {
        val routes = HttpRoutes.of[IO] {
          case GET -> Root / "static" =>
            Ok("no-cookies")
          case GET -> Root / "refresh" =>
            Ok("updated").map(_.addCookie(ResponseCookie("C3VK", "new-token")))
        }

        for {
          persistedRef <- Ref.of[IO, List[(CIString, Map[String, String])]](Nil)
          inMemory     <- CookieStore.inMemoryDojoScoped
          _            <- inMemory.updateCookiesForHost(CodeDojo.LuoGu.domain, List(new HttpCookie("_uid", "99")))
          persistingStore = CookieStore.withPersistence(
            inMemory,
            (host, cookies) =>
              persistedRef.update(_ :+ (host -> cookies.map(c => c.getName -> c.getValue).toMap))
          )
          client = CookieRedirectMiddleware(persistingStore)(Client.fromHttpApp(routes.orNotFound))
          _        <- client.expect[String](uri"https://www.luogu.com.cn/static")
          _        <- client.expect[String](uri"https://kenkoooo.com/refresh")
          beforeUp <- persistedRef.get
          _        <- client.expect[String](uri"https://www.luogu.com.cn/refresh")
          afterUp  <- persistedRef.get
          kenkooo  <- inMemory.getCookiesForHost(CIString("kenkoooo.com"))
        } yield {
          // Neither the cookie-free response nor the non-dojo host should trigger persistence.
          beforeUp shouldBe empty
          kenkooo shouldBe empty
          afterUp should have size 1
          afterUp.head._1 shouldBe CIString("www.luogu.com.cn")
          afterUp.head._2 shouldBe Map("_uid" -> "99", "C3VK" -> "new-token")
        }
      }
    }

    "multi-hop redirects within the hop limit" - {
      "follows redirects up to maxRedirects, resolving relative/query/absolute Locations and refreshing cookies per hop" in {
        val routes = HttpRoutes.of[IO] {
          case req @ GET -> Root / "step0" =>
            val seen = req.cookies.map(c => s"${c.name}=${c.content}").mkString(",")
            Found(Location(uri"/step1?from=0"))
              .map(_.addCookie(ResponseCookie("C3VK", "hop1")))
              .map(_.putHeaders(Header.Raw(CIString("X-Seen"), seen)))
          case req @ GET -> Root / "step1" =>
            val from = req.uri.query.params.getOrElse("from", "")
            val c3vk = req.cookies.find(_.name == "C3VK").map(_.content).getOrElse("")
            if from == "0" && c3vk == "hop1" then
              MovedPermanently(Location(uri"https://www.luogu.com.cn/step2"))
                .map(_.addCookie(ResponseCookie("C3VK", "hop2")))
            else BadRequest(s"unexpected step1 state: from=$from, c3vk=$c3vk")
          case req @ GET -> Root / "step2" =>
            val c3vkValues = req.cookies.filter(_.name.equalsIgnoreCase("C3VK")).map(_.content)
            if c3vkValues == List("hop2") then
              SeeOther(Location(uri"final"))
                .map(_.addCookie(ResponseCookie("C3VK", "hop3")))
            else BadRequest(s"unexpected step2 cookies: $c3vkValues")
          case req @ GET -> Root / "final" =>
            val cookies = req.cookies.map(c => s"${c.name}=${c.content}").sorted.mkString(";")
            Ok(s"done:$cookies")
        }

        for {
          store <- CookieStore.inMemory(
            Map(CodeDojo.LuoGu.domain -> List(new HttpCookie("_uid", "7"), new HttpCookie("C3VK", "expired")))
          )
          client = CookieRedirectMiddleware(store, maxRedirects = 3)(Client.fromHttpApp(routes.orNotFound))
          body   <- client.expect[String](uri"https://www.luogu.com.cn/step0")
          stored <- store.findCookieForHost(CodeDojo.LuoGu.domain, CIString("C3VK"))
        } yield {
          body shouldBe "done:C3VK=hop3;_uid=7"
          stored.value.getValue shouldBe "hop3"
        }
      }

      "converts POST to GET with empty body and strips payload headers on 302 while preserving method and body on 307/308" in {
        for {
          seenRef <- Ref.of[IO, List[(Method, Uri, String, Boolean)]](Nil)
          routes = HttpRoutes.of[IO] {
            case req @ POST -> Root / "submit-302" =>
              req.as[String].flatMap { body =>
                seenRef.update(_ :+ (req.method, req.uri, body, req.headers.get[`Content-Type`].isDefined)) *>
                  Found(Location(uri"/submissions/me")).map(_.addCookie(ResponseCookie("REVEL_SESSION", "refreshed")))
              }
            case req @ GET -> Root / "submissions" / "me" =>
              req.as[String].flatMap { body =>
                seenRef.update(_ :+ (req.method, req.uri, body, req.headers.get[`Content-Type`].isDefined)) *>
                  Ok("submission-page")
              }
            case req @ POST -> Root / "submit-307" =>
              req.as[String].flatMap { body =>
                seenRef.update(_ :+ (req.method, req.uri, body, req.headers.get[`Content-Type`].isDefined)) *>
                  TemporaryRedirect(Location(uri"/submit-307-target"))
              }
            case req @ POST -> Root / "submit-307-target" =>
              req.as[String].flatMap { body =>
                seenRef.update(_ :+ (req.method, req.uri, body, req.headers.get[`Content-Type`].isDefined)) *>
                  Ok(s"replayed:$body")
              }
          }
          store <- CookieStore.inMemory
          client = CookieRedirectMiddleware(store)(Client.fromHttpApp(routes.orNotFound))
          post302Resp <- client.expect[String](
            Request[IO](Method.POST, uri"https://atcoder.jp/submit-302").withEntity(UrlForm("code" -> "print(1)"))
          )
          post307Resp <- client.expect[String](
            Request[IO](Method.POST, uri"https://atcoder.jp/submit-307").withEntity("payload-body")
          )
          seen <- seenRef.get
        } yield {
          post302Resp shouldBe "submission-page"
          post307Resp shouldBe "replayed:payload-body"
          seen should have size 4
          seen(0)._1 shouldBe Method.POST
          seen(0)._4 shouldBe true
          seen(1) shouldBe (Method.GET, uri"https://atcoder.jp/submissions/me", "", false)
          seen(2)._1 shouldBe Method.POST
          seen(3)._1 shouldBe Method.POST
          seen(3)._3 shouldBe "payload-body"
          seen(3)._4 shouldBe true
        }
      }

      "isolates cookies and strips Authorization and Host headers on cross-origin redirects while preserving Authorization on same-origin redirects" in {
        val routes = HttpRoutes.of[IO] {
          case req @ GET -> Root / "same-origin-start" =>
            Found(Location(uri"/same-origin-end"))
          case req @ GET -> Root / "same-origin-end" =>
            val auth = req.headers.get[Authorization].map(_.value).getOrElse("none")
            Ok(s"auth=$auth")
          case req @ GET -> Root / "cross-origin-start" =>
            Found(Location(uri"https://b.example.org/landing"))
          case req @ GET -> Root / "landing" =>
            val auth    = req.headers.get[Authorization].map(_.value).getOrElse("none")
            val hostHdr = req.headers.get[Host].map(_.value).getOrElse("none")
            val cookies = req.cookies.map(c => s"${c.name}=${c.content}").sorted.mkString(";")
            Ok(s"host=${req.uri.host.map(_.value).getOrElse("")}|auth=$auth|hostHdr=$hostHdr|cookies=$cookies")
        }

        for {
          store <- CookieStore.inMemory(
            Map(
              CIString("a.example.com") -> List(new HttpCookie("a_secret", "top-secret")),
              CIString("b.example.org") -> List(new HttpCookie("b_token", "public-b"))
            )
          )
          client = CookieRedirectMiddleware(store)(Client.fromHttpApp(routes.orNotFound))
          authHeader = Authorization(Credentials.Token(AuthScheme.Bearer, "secret-token"))
          sameOriginResp <- client.expect[String](
            Request[IO](
              Method.GET,
              uri"https://a.example.com/same-origin-start",
              headers = Headers(authHeader)
            )
          )
          crossOriginResp <- client.expect[String](
            Request[IO](
              Method.GET,
              uri"https://a.example.com/cross-origin-start",
              headers = Headers(authHeader, Host("a.example.com"))
            )
          )
        } yield {
          sameOriginResp shouldBe "auth=Bearer secret-token"
          // Stale Host: a.example.com must be stripped so the target origin receives its own host instead.
          crossOriginResp shouldBe "host=b.example.org|auth=none|hostHdr=b.example.org|cookies=b_token=public-b"
        }
      }

      "releases intermediate 3xx response resources before following the next hop" in {
        for {
          eventsRef <- Ref.of[IO, List[String]](Nil)
          trackingClient = Client[IO] { req =>
            val step = req.uri.path.renderString
            Resource.make(
              eventsRef.update(_ :+ s"acquire:$step").as {
                if step == "/hop0" then
                  Response[IO](status = Status.Found, headers = Headers(Location(uri"/hop1")))
                else if step == "/hop1" then
                  Response[IO](status = Status.Found, headers = Headers(Location(uri"/hop2")))
                else Response[IO](status = Status.Ok).withEntity("ok")
              }
            )(_ => eventsRef.update(_ :+ s"release:$step"))
          }
          store <- CookieStore.inMemory
          client = CookieRedirectMiddleware(store, maxRedirects = 3)(trackingClient)
          body   <- client.expect[String](uri"https://example.com/hop0")
          events <- eventsRef.get
        } yield {
          body shouldBe "ok"
          events shouldBe List(
            "acquire:/hop0",
            "release:/hop0",
            "acquire:/hop1",
            "release:/hop1",
            "acquire:/hop2",
            "release:/hop2"
          )
        }
      }
    }

    "redirect hop limit enforcement" - {
      "fails cleanly with TooManyRedirectsException and stops issuing requests once maxRedirects is exceeded" in {
        for {
          countRef <- Ref.of[IO, Int](0)
          routes = HttpRoutes.of[IO] { case req @ GET -> Root / "loop" =>
            val hop = req.uri.query.params.get("n").flatMap(_.toIntOption).getOrElse(0)
            countRef.update(_ + 1) *>
              Found(Location(Uri.unsafeFromString(s"/loop?n=${hop + 1}")))
                .map(_.addCookie(ResponseCookie("hop", hop.toString)))
          }
          store <- CookieStore.inMemory
          client = CookieRedirectMiddleware(store, maxRedirects = 2)(Client.fromHttpApp(routes.orNotFound))
          result <- client.expect[String](uri"https://example.com/loop?n=0").attempt
          calls  <- countRef.get
          lastCookie <- store.findCookieForHost(CIString("example.com"), CIString("hop"))
        } yield {
          // 1 initial request (n=0) + 2 followed redirects (n=1, n=2) = 3 total requests; n=3 must never be requested.
          calls shouldBe 3
          lastCookie.value.getValue shouldBe "2"
          result.left.toOption.value shouldBe TooManyRedirectsException(
            maxRedirects = 2,
            requestUri = uri"https://example.com/loop?n=2",
            redirectLocation = uri"https://example.com/loop?n=3"
          )
        }
      }

      "supports maxRedirects = 0 by allowing non-redirect responses and rejecting redirects after 1 request" in {
        for {
          countRef <- Ref.of[IO, Int](0)
          routes = HttpRoutes.of[IO] {
            case GET -> Root / "ok" =>
              Ok("direct")
            case GET -> Root / "redirect" =>
              countRef.update(_ + 1) *> Found(Location(uri"/target"))
          }
          store <- CookieStore.inMemory
          client = CookieRedirectMiddleware(store, maxRedirects = 0)(Client.fromHttpApp(routes.orNotFound))
          okResp  <- client.expect[String](uri"https://example.com/ok")
          errResp <- client.expect[String](uri"https://example.com/redirect").attempt
          calls   <- countRef.get
        } yield {
          okResp shouldBe "direct"
          calls shouldBe 1
          errResp.left.toOption.value shouldBe a[TooManyRedirectsException]
        }
      }

      "releases the final rejected 3xx response resource when redirect limit is exceeded" in {
        for {
          openCountRef <- Ref.of[IO, Int](0)
          trackingClient = Client[IO] { _ =>
            Resource.make(
              openCountRef.update(_ + 1).as(
                Response[IO](status = Status.Found, headers = Headers(Location(uri"/again")))
              )
            )(_ => openCountRef.update(_ - 1))
          }
          store <- CookieStore.inMemory
          client = CookieRedirectMiddleware(store, maxRedirects = 2)(trackingClient)
          result    <- client.expect[String](uri"https://example.com/again").attempt
          openCount <- openCountRef.get
        } yield {
          result.left.toOption.value shouldBe a[TooManyRedirectsException]
          openCount shouldBe 0
        }
      }

      "rejects negative maxRedirects" in IO {
        val dummyStore = new CookieStore {
          override def updateCookiesForHost(host: CIString, cookies: List[HttpCookie]): IO[Unit] = IO.unit
          override def getCookiesForHost(host: CIString): IO[List[HttpCookie]]                   = IO.pure(Nil)
          override def clearCookiesForHost(host: CIString): IO[Unit]                             = IO.unit
        }
        val dummyClient = Client.fromHttpApp(HttpRoutes.empty[IO].orNotFound)

        an[IllegalArgumentException] should be thrownBy {
          CookieRedirectMiddleware(dummyStore, maxRedirects = -1)(dummyClient)
        }
      }
    }

    "missing-Location and non-redirecting 3xx responses" - {
      "returns 302 and 301 responses without a Location header cleanly while still capturing Set-Cookie" in {
        val routes = HttpRoutes.of[IO] {
          case GET -> Root / "missing-302" =>
            IO.pure(
              Response[IO](status = Status.Found)
                .addCookie(ResponseCookie("notice", "present"))
                .withEntity("no-location-302")
            )
          case GET -> Root / "missing-301" =>
            IO.pure(Response[IO](status = Status.MovedPermanently).withEntity("no-location-301"))
          case GET -> Root / "empty-location" =>
            IO.pure(
              Response[IO](
                status = Status.Found,
                headers = Headers(Header.Raw(CIString("Location"), ""))
              ).withEntity("empty-location-302")
            )
          case GET -> Root / "not-modified" =>
            IO.pure(Response[IO](status = Status.NotModified))
        }

        for {
          store <- CookieStore.inMemory
          client = CookieRedirectMiddleware(store)(Client.fromHttpApp(routes.orNotFound))
          r302 <- client.run(Request[IO](Method.GET, uri"https://example.com/missing-302")).use { resp =>
            resp.as[String].map((resp.status, _))
          }
          r301 <- client.run(Request[IO](Method.GET, uri"https://example.com/missing-301")).use { resp =>
            resp.as[String].map((resp.status, _))
          }
          rEmpty <- client.run(Request[IO](Method.GET, uri"https://example.com/empty-location")).use { resp =>
            resp.as[String].map((resp.status, _))
          }
          r304 <- client.status(Request[IO](Method.GET, uri"https://example.com/not-modified"))
          captured <- store.findCookieForHost(CIString("example.com"), CIString("notice"))
        } yield {
          r302 shouldBe (Status.Found, "no-location-302")
          r301 shouldBe (Status.MovedPermanently, "no-location-301")
          rEmpty shouldBe (Status.Found, "empty-location-302")
          r304 shouldBe Status.NotModified
          captured.value.getValue shouldBe "present"
        }
      }
    }

    "HttpClientManager real seam" - {
      "supports offline in-memory fixture wiring via HttpClientManager.inMemory without IntelliJ globals" in {
        val routes = HttpRoutes.of[IO] {
          case req @ GET -> Root / "start" =>
            val token = req.cookies.find(_.name == "seed").map(_.content).getOrElse("")
            if token == "initial" then
              Found(Location(uri"/finish")).map(_.addCookie(ResponseCookie("session", "issued")))
            else Unauthorized(org.http4s.headers.`WWW-Authenticate`(org.http4s.Challenge("Bearer", "test")))
          case req @ GET -> Root / "finish" =>
            val cookies = req.cookies.map(c => s"${c.name}=${c.content}").sorted.mkString(";")
            Ok(cookies)
        }

        for {
          manager <- HttpClientManager.inMemory(
            httpApp = routes.orNotFound,
            initialCookies = Map(CodeDojo.AtCoder.domain -> List(new HttpCookie("seed", "initial"))),
            maxRedirects = 3
          )
          responseBody <- manager.getClient.use(_.expect[String](uri"https://atcoder.jp/start"))
          session      <- manager.findCookieForHost(CodeDojo.AtCoder.domain, CIString("session"))
          allCookies   <- manager.getCookiesForHost(CodeDojo.AtCoder.domain)
          _            <- manager.clearCookiesForHost(CodeDojo.AtCoder.domain)
          afterClear   <- manager.getCookiesForHost(CodeDojo.AtCoder.domain)
        } yield {
          responseBody shouldBe "seed=initial;session=issued"
          session.value.getValue shouldBe "issued"
          allCookies.map(_.getName).toSet shouldBe Set("seed", "session")
          afterClear shouldBe empty
        }
      }

      "keeps direct CookieStore updates separate from response-triggered persistence (production wiring shape)" in {
        val routes = HttpRoutes.of[IO] { case req @ GET -> Root / "check" =>
          val uid = req.cookies.find(_.name == "_uid").map(_.content).getOrElse("")
          Ok(s"uid=$uid").map(_.addCookie(ResponseCookie("C3VK", "refreshed")))
        }

        for {
          persistedRef <- Ref.of[IO, List[(CIString, Map[String, String])]](Nil)
          directStore  <- CookieStore.inMemoryDojoScoped
          persistingStore = CookieStore.withPersistence(
            directStore,
            (host, cookies) => persistedRef.update(_ :+ (host -> cookies.map(c => c.getName -> c.getValue).toMap))
          )
          manager: HttpClientManager = new MiddlewareHttpClientManager(
            clientResource = Resource.pure(Client.fromHttpApp(routes.orNotFound)),
            directCookieStore = directStore,
            middlewareCookieStore = persistingStore
          )
          _               <- manager.updateCookiesForHost(CodeDojo.LuoGu.domain, List(new HttpCookie("_uid", "100")))
          persistedDirect <- persistedRef.get
          body            <- manager.getClient.use(_.expect[String](uri"https://www.luogu.com.cn/check"))
          persistedAfter  <- persistedRef.get
          storedC3vk      <- manager.findCookieForHost(CodeDojo.LuoGu.domain, CIString("C3VK"))
        } yield {
          persistedDirect shouldBe empty
          body shouldBe "uid=100"
          persistedAfter shouldBe List(
            CIString("www.luogu.com.cn") -> Map("_uid" -> "100", "C3VK" -> "refreshed")
          )
          storedC3vk.value.getValue shouldBe "refreshed"
        }
      }
    }
  }
}
