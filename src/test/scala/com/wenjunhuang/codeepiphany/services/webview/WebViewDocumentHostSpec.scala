package com.wenjunhuang.codeepiphany.services.webview

import cats.effect.{ IO, Ref }
import cats.effect.testing.scalatest.AsyncIOSpec
import cats.syntax.all.*
import com.wenjunhuang.codeepiphany.model.CodeDojo
import com.wenjunhuang.codeepiphany.utils.ResourceHttpServer
import org.http4s.{ Headers, MediaType, Method }
import org.http4s.headers.`Content-Type`
import org.scalatest.OptionValues
import org.scalatest.freespec.AsyncFreeSpec
import org.scalatest.matchers.should.Matchers
import org.typelevel.ci.CIString

import java.awt.Color
import java.nio.charset.StandardCharsets
import java.util.Base64
import java.util.concurrent.atomic.AtomicReference

class WebViewDocumentHostSpec extends AsyncFreeSpec with AsyncIOSpec with Matchers with OptionValues {

  private val darkTheme = WebViewThemeSnapshot(
    backgroundColor = new Color(30, 31, 34),
    foregroundColor = new Color(188, 190, 196),
    panelBackground = new Color(43, 45, 48),
    linkActiveForegroundColor = new Color(84, 138, 247),
    separatorColor = new Color(67, 69, 74),
    fontName = "JetBrains Mono",
    fontSize = 14,
    lineHeight = 1.4,
    bodyPadding = Some(WebViewPadding(6, 10, 6, 12)),
    overlayScrollbarStyle = "/* dark-overlay-scrollbar */"
  )

  private val lightTheme = WebViewThemeSnapshot(
    backgroundColor = new Color(255, 255, 255),
    foregroundColor = new Color(8, 8, 8),
    panelBackground = new Color(247, 248, 250),
    linkActiveForegroundColor = new Color(36, 112, 179),
    separatorColor = new Color(209, 209, 209),
    fontName = "Fira Code",
    fontSize = 13,
    lineHeight = 1.2,
    bodyPadding = None,
    overlayScrollbarStyle = "/* light-overlay-scrollbar */"
  )

  private def makeHost(
    themeProvider: () => WebViewThemeSnapshot = () => darkTheme,
    onLinkClicked: String => Unit = _ => (),
    remotePolicy: WebViewRemoteRequestPolicy = WebViewRemoteRequestPolicy.PassThrough,
    initialDocument: WebViewDocument = WebViewDocument.ChallengeDescription(None),
    resourceLoader: String => Option[Array[Byte]] = WebViewDocumentHost.classpathResourceLoader,
    autoStart: Boolean = true
  ): (WebViewDocumentHost, InMemoryWebViewTransport) = {
    val transport = new InMemoryWebViewTransport()
    val host = new WebViewDocumentHost(
      transport = transport,
      themeSnapshotProvider = themeProvider,
      onLinkClicked = onLinkClicked,
      remoteRequestPolicy = remotePolicy,
      initialDocument = initialDocument,
      resourceLoader = resourceLoader
    )
    if autoStart then host.start()
    (host, transport)
  }

  "WebViewDocumentHost" - {

    "explicit post-construction lifecycle and transport seam" - {
      "does not start transport during construction and requires explicit start before loading" in {
        IO {
          val (host, transport) = makeHost(autoStart = false)

          host.isStarted shouldBe false
          transport.isStarted shouldBe false

          an[IllegalStateException] should be thrownBy {
            host.reload()
          }
          an[IllegalStateException] should be thrownBy {
            transport.fetchRoute(WebViewDocumentHost.DescriptionRoutePath)
          }

          host.start()
          host.start() // idempotent

          host.isStarted shouldBe true
          transport.isStarted shouldBe true
          transport.loadedPaths shouldBe empty

          host.reload()
          transport.loadedPaths shouldBe List(WebViewDocumentHost.DescriptionIndexPath)

          host.dispose()
          transport.isDisposed shouldBe true
        }
      }

      "coordinates zoom scripts, viewer state callbacks, copy, link clicks, and style reloads across the seam" in {
        for {
          clickedLinks <- Ref.of[IO, List[String]](Nil)
          result <- IO {
            val clicked = new java.util.concurrent.ConcurrentLinkedQueue[String]()
            val (host, transport) = makeHost(onLinkClicked = url => clicked.add(url))

            host.zoom shouldBe 100.0
            host.canZoomIn shouldBe true
            host.canZoomOut shouldBe true

            host.zoom = 125.0
            host.zoomIn()
            host.zoomOut()
            host.actualZoom()
            host.reloadStyles()
            host.performCopy()

            transport.executedScripts shouldBe List(
              "setZoom(125.0)",
              "zoomIn()",
              "zoomOut()",
              "actualZoom()",
              "reloadStyles()"
            )
            transport.copyCount shouldBe 1

            transport.simulateViewerState(WebViewViewerState(zoom = 500.0, canZoomIn = false, canZoomOut = true))
            host.zoom shouldBe 500.0
            host.canZoomIn shouldBe false
            host.canZoomOut shouldBe true

            transport.simulateLinkClick("https://codeforces.com/problemset/problem/1/A")
            clicked.poll()
          }
          _ <- clickedLinks.update(_ :+ result)
          recorded <- clickedLinks.get
        } yield {
          recorded shouldBe List("https://codeforces.com/problemset/problem/1/A")
        }
      }
    }

    "HTML template rendering and typed document requests" - {
      "renders default empty description state when no challenge is selected" in {
        IO {
          val (_, transport) = makeHost()
          val response       = transport.fetchRoute(WebViewDocumentHost.DescriptionRoutePath)

          response.status shouldBe 200
          response.contentType should startWith("text/html")
          val html = response.bodyAsUtf8
          html should include(WebViewDocumentHost.DefaultEmptyDescriptionHtml)
          html should include("""href="/intellijStyle.css"""")
          html should not include WebViewDocumentHost.DescriptionContentPlaceholder
          html should not include WebViewDocumentHost.ExtraHeaderPlaceholder
        }
      }

      "renders typed ChallengeDescriptionDocument HTML and safely preserves math dollars and literal placeholders" in {
        IO {
          val (host, transport) = makeHost()
          val problemHtml =
            """<div class="problem-statement"><p>Compute $$$a + b$$$ and ignore literal <!--extraHeader--> token with \frac{1}{2}.</p></div>"""

          host.setChallengeDescription(
            Some(
              ChallengeDescriptionDocument(
                contentHtml = problemHtml,
                customCss = ".problem-statement { color: red; }",
                dojo = CodeDojo.CodeForces
              )
            )
          )

          transport.loadedPaths shouldBe List(WebViewDocumentHost.DescriptionIndexPath)

          val response = transport.fetchRoute("/challengeDescription/index.html?1700000000")
          response.status shouldBe 200
          val html = response.bodyAsUtf8
          html should include(problemHtml)
          html should include("window.MathJax")
          // Extra header should only be injected once in <head>, not inside body content.
          html.split("window\\.MathJax", -1).length - 1 shouldBe 1
        }
      }

      "renders LeetCode solution article route with Base64-encoded markdown and dojo" in {
        IO {
          val (host, transport) = makeHost(initialDocument = WebViewDocument.LeetCodeArticle(None))
          val markdown          = "# Two Sum\nUse a hash map: $O(n)$."
          host.setLeetCodeArticle(
            Some(
              LeetCodeArticleDocument(
                markdownContent = markdown,
                dojo = CodeDojo.LeetCodeCN
              )
            )
          )

          transport.loadedPaths shouldBe List(WebViewDocumentHost.ArticleIndexPath)
          val response = transport.fetchRoute(WebViewDocumentHost.ArticleRoutePath)
          response.status shouldBe 200
          val html            = response.bodyAsUtf8
          val expectedContent = Base64.getEncoder.encodeToString(markdown.getBytes(StandardCharsets.UTF_8))
          val expectedDojo    = Base64.getEncoder.encodeToString(CodeDojo.LeetCodeCN.value.getBytes(StandardCharsets.UTF_8))

          html should include(expectedContent)
          html should include(expectedDojo)
          html should not include WebViewDocumentHost.ArticleContentPlaceholder
          html should not include WebViewDocumentHost.ArticleDojoPlaceholder
        }
      }
    }

    "dark and light theme-variable CSS generation" - {
      "generates --darkMode: 1 and dark theme tokens from a dark theme snapshot" in {
        IO {
          val (_, transport) = makeHost(themeProvider = () => darkTheme)
          val response       = transport.fetchRoute("/intellijStyle.css?timestamp=12345")

          response.status shouldBe 200
          response.contentType should startWith("text/css")
          val css = response.bodyAsUtf8

          darkTheme.isDarkMode shouldBe true
          css should include("--darkMode: 1;")
          css should include("background-color: rgba(30, 31, 34, 1.0);")
          css should include("color: rgba(188, 190, 196, 1.0);")
          css should include("font-family :JetBrains Mono,")
          css should include("font-size: 14px;")
          css should include("line-height: 1.4;")
          css should include("padding: 6px 10px 6px 12px;")
          css should include("color: rgba(84, 138, 247, 1.0)")
          css should include("border-left: 2px solid rgba(84, 138, 247, 0.4)")
          css should include("border: 1px solid rgba(67, 69, 74, 1.0);")
          css should include("background-color: rgba(43, 45, 48, 1.0)")
          css should include("/* dark-overlay-scrollbar */")
        }
      }

      "generates --darkMode: 0 and light theme tokens from a light theme snapshot and reacts live to theme switches" in {
        IO {
          val activeTheme    = new AtomicReference[WebViewThemeSnapshot](darkTheme)
          val (_, transport) = makeHost(themeProvider = () => activeTheme.get())

          transport.fetchRoute(WebViewDocumentHost.StyleRoutePath).bodyAsUtf8 should include("--darkMode: 1;")

          activeTheme.set(lightTheme)
          lightTheme.isDarkMode shouldBe false
          val lightCss = transport.fetchRoute(WebViewDocumentHost.StyleRoutePath).bodyAsUtf8

          lightCss should include("--darkMode: 0;")
          lightCss should include("background-color: rgba(255, 255, 255, 1.0);")
          lightCss should include("color: rgba(8, 8, 8, 1.0);")
          lightCss should include("font-family :Fira Code,")
          lightCss should include("font-size: 13px;")
          lightCss should include("line-height: 1.2;")
          lightCss should include("padding: 0;")
          lightCss should include("/* light-overlay-scrollbar */")
        }
      }
    }

    "dojo CSS and custom dojo CSS merging" - {
      "injects dojo-specific CSS rules and appends user custom CSS last" in {
        IO {
          val (host, transport) = makeHost(themeProvider = () => darkTheme)
          val customCss         = "#container { max-width: 900px; }"

          host.setChallengeDescription(
            Some(
              ChallengeDescriptionDocument(
                contentHtml = "<p>Problem</p>",
                customCss = customCss,
                dojo = CodeDojo.LeetCode
              )
            )
          )

          val lcCss = transport.fetchRoute(WebViewDocumentHost.StyleRoutePath).bodyAsUtf8
          val expectedContrasted = WebViewThemeSnapshot.webRgba(darkTheme.contrastedForeground)
          lcCss should include(s"border-left: 2px solid $expectedContrasted;")
          lcCss should include(customCss)
          lcCss.indexOf(customCss) should be > lcCss.indexOf("#container pre")

          host.setChallengeDescription(
            Some(
              ChallengeDescriptionDocument(
                contentHtml = "<p>HR</p>",
                customCss = ".hr-custom { margin: 4px; }",
                dojo = CodeDojo.HackerRank
              )
            )
          )
          val hrCss = transport.fetchRoute(WebViewDocumentHost.StyleRoutePath).bodyAsUtf8
          hrCss should include("#container strong")
          hrCss should include(s"color: $expectedContrasted;")
          hrCss should include(".hr-custom { margin: 4px; }")

          host.setChallengeDescription(
            Some(
              ChallengeDescriptionDocument(
                contentHtml = "<p>CF</p>",
                customCss = "",
                dojo = CodeDojo.CodeForces
              )
            )
          )
          val cfCss = transport.fetchRoute(WebViewDocumentHost.StyleRoutePath).bodyAsUtf8
          cfCss should include(".problem-statement .test-example-line-even")
          cfCss should include("background-color: rgba(30, 31, 34, 1.0);")

          host.setChallengeDescription(
            Some(
              ChallengeDescriptionDocument(
                contentHtml = "<p>AC</p>",
                customCss = "",
                dojo = CodeDojo.AtCoder
              )
            )
          )
          val acCss = transport.fetchRoute(WebViewDocumentHost.StyleRoutePath).bodyAsUtf8
          acCss should include("#task-statement")

          host.setChallengeDescription(
            Some(
              ChallengeDescriptionDocument(
                contentHtml = "<p>LG</p>",
                customCss = ".luogu-only { padding: 2px; }",
                dojo = CodeDojo.LuoGu
              )
            )
          )
          val lgCss = transport.fetchRoute(WebViewDocumentHost.StyleRoutePath).bodyAsUtf8
          lgCss should include(".luogu-only { padding: 2px; }")
          lgCss should not include "#task-statement"
          lgCss should not include ".problem-statement"

          host.setChallengeDescription(None)
          val emptyCss = transport.fetchRoute(WebViewDocumentHost.StyleRoutePath).bodyAsUtf8
          emptyCss should not include ".luogu-only"
          emptyCss should include("--darkMode: 1;")
        }
      }
    }

    "dojo KaTeX and MathJax header selection" - {
      "injects the matching math header script for CodeForces, AtCoder, and LuoGu, and none for others" in {
        IO {
          val (host, transport) = makeHost()

          host.setChallengeDescription(
            Some(ChallengeDescriptionDocument("<p>CF</p>", "", CodeDojo.CodeForces))
          )
          val cfHtml = transport.fetchRoute(WebViewDocumentHost.DescriptionRoutePath).bodyAsUtf8
          cfHtml should include("MathJax.js")
          cfHtml should include("inlineMath: [['$$$','$$$']]")
          cfHtml should include("displayMath: [['$$$$$$','$$$$$$']]")

          host.setChallengeDescription(
            Some(ChallengeDescriptionDocument("<p>AC</p>", "", CodeDojo.AtCoder))
          )
          val acHtml = transport.fetchRoute(WebViewDocumentHost.DescriptionRoutePath).bodyAsUtf8
          acHtml should include("atcoder/jquery-1.9.1.min.js")
          acHtml should include("var katexOptions")
          acHtml should include("renderMathInElement(document.body, katexOptions)")

          host.setChallengeDescription(
            Some(ChallengeDescriptionDocument("<p>LG</p>", "", CodeDojo.LuoGu))
          )
          val lgHtml = transport.fetchRoute(WebViewDocumentHost.DescriptionRoutePath).bodyAsUtf8
          lgHtml should include("renderMathInElement(document.body")
          lgHtml should include("{left: '$', right: '$', display: false}")
          lgHtml should not include "MathJax.js"

          for dojo <- List(CodeDojo.LeetCode, CodeDojo.LeetCodeCN, CodeDojo.HackerRank) do {
            host.setChallengeDescription(
              Some(ChallengeDescriptionDocument(s"<p>${dojo.value}</p>", "", dojo))
            )
            val html = transport.fetchRoute(WebViewDocumentHost.DescriptionRoutePath).bodyAsUtf8
            html should not include "MathJax.js"
            html should not include "atcoder/jquery-1.9.1.min.js"
            html should not include "var katexOptions"
          }
          succeed
        }
      }
    }

    "route dispatch and static resource handling" - {
      "serves bundled static webview assets with expected MIME types and rejects missing or traversal paths with 404" in {
        IO {
          val (_, transport) = makeHost()

          val jquery = transport.fetchRoute("/challengeDescription/atcoder/jquery-1.9.1.min.js")
          jquery.status shouldBe 200
          jquery.contentType shouldBe "application/javascript"
          jquery.body.nonEmpty shouldBe true

          val missing = transport.fetchRoute("/challengeDescription/does-not-exist.js")
          missing.status shouldBe 404

          val traversal = transport.fetchRoute("/../META-INF/plugin.xml")
          traversal.status shouldBe 404
        }
      }

      "returns 404 when a template resource is missing" in {
        IO {
          val (_, transport) = makeHost(resourceLoader = _ => None)
          val desc           = transport.fetchRoute(WebViewDocumentHost.DescriptionRoutePath)
          val article        = transport.fetchRoute(WebViewDocumentHost.ArticleRoutePath)

          desc.status shouldBe 404
          article.status shouldBe 404
        }
      }

      "supports thread-safe concurrent route registration and dispatch on ResourceHttpServer without starting a socket" in {
        val server = new ResourceHttpServer("webview", 0)
        server.setRouteDispatcher(path => Some(WebViewRouteResponse.okUtf8("text/plain", s"fallback:$path")))
        (1 to 50).toList
          .parTraverse_ { i =>
            IO.delay {
              server.addCustomResponse(s"/static/$i", s"v$i".getBytes(StandardCharsets.UTF_8), "text/plain")
              server.addRoute(s"/dynamic/$i", () => WebViewRouteResponse.okUtf8("text/plain", s"d$i"))
            }
          }
          .map { _ =>
            server.getListeningPort shouldBe None
            server.getResourcePath shouldBe "webview"
            (1 to 50).foreach { i =>
              server.resolveRoute(s"/static/$i").value.bodyAsUtf8 shouldBe s"v$i"
              server.resolveRoute(s"/dynamic/$i?q=1").value.bodyAsUtf8 shouldBe s"d$i"
            }
            server.resolveRoute("/unregistered").value.bodyAsUtf8 shouldBe "fallback:/unregistered"
          }
      }
    }

    "remote request header rewriting and POST body header preservation" - {
      "does not intercept remote requests under PassThrough policy" in {
        val (_, transport) = makeHost(remotePolicy = WebViewRemoteRequestPolicy.PassThrough)
        val req = WebViewRemoteRequest(
          method = Method.POST,
          url = "https://leetcode.com/graphql",
          headers = Headers("X-Client" -> "webview"),
          body = """{"query":"{ viewer }"}""".getBytes(StandardCharsets.UTF_8),
          isMainFrame = false
        )
        transport.sendRemoteRequest(req).map(_ shouldBe None)
      }

      "preserves custom headers (X-CSRFToken, Referer, Content-Type) and body bytes on non-empty POST iframe requests" in {
        val (_, transport) = makeHost(
          remotePolicy = WebViewRemoteRequestPolicy.leetCodeIframe(IO.pure("secret-csrf-token-99"))
        )
        val payload = """{"operationName":"questionData","variables":{"titleSlug":"two-sum"}}"""
        val postReq = WebViewRemoteRequest(
          method = Method.POST,
          url = "https://leetcode.com/graphql",
          headers = Headers(
            "X-Original-Header" -> "keep-me",
            "Referer"           -> "http://localhost:51234/leetCodeSolutionArticle/index.html"
          ),
          body = payload.getBytes(StandardCharsets.UTF_8),
          isMainFrame = false
        )

        for {
          maybeRewritten <- transport.sendRemoteRequest(postReq)
          rewritten       = maybeRewritten.value
          bodyText       <- rewritten.bodyText.compile.string
        } yield {
          rewritten.method shouldBe Method.POST
          rewritten.uri.renderString shouldBe "https://leetcode.com/graphql"
          bodyText shouldBe payload

          rewritten.headers.get(CIString("X-CSRFToken")).value.head.value shouldBe "secret-csrf-token-99"
          val referers = rewritten.headers.get(CIString("Referer")).value.toList.map(_.value)
          referers shouldBe List("https://leetcode.com")
          rewritten.headers.get(CIString("X-Original-Header")).value.head.value shouldBe "keep-me"
          rewritten.headers.get(CIString("Accept")).value.head.value should include("text/html")
          rewritten.headers.get(CIString("Accept-Language")).value.head.value should include("en-US")
          rewritten.headers.get[`Content-Type`].value.mediaType shouldBe MediaType.application.json
        }
      }

      "merges extraHeaders onto non-empty POST bodies in mergeRemoteRequest while preserving existing Content-Type" in {
        val body = "field1=value1&field2=value2"
        val req = WebViewRemoteRequest(
          method = Method.POST,
          url = "https://leetcode.com/problems/two-sum/submit/",
          headers = Headers(
            "Content-Type" -> "application/x-www-form-urlencoded",
            "X-Keep"       -> "yes"
          ),
          body = body.getBytes(StandardCharsets.UTF_8),
          isMainFrame = false
        )
        val extra = Headers(
          "X-CSRFToken" -> "token-123",
          "Referer"     -> "https://leetcode.com"
        )

        for {
          merged     <- WebViewDocumentHost.mergeRemoteRequest(req, extra)
          mergedBody <- merged.bodyText.compile.string
        } yield {
          mergedBody shouldBe body
          merged.headers.get(CIString("X-CSRFToken")).value.head.value shouldBe "token-123"
          merged.headers.get(CIString("Referer")).value.head.value shouldBe "https://leetcode.com"
          merged.headers.get(CIString("X-Keep")).value.head.value shouldBe "yes"
          merged.headers.get[`Content-Type`].value.mediaType shouldBe MediaType.application.`x-www-form-urlencoded`
        }
      }

      "rewrites non-GraphQL LeetCode iframe GET requests without X-CSRFToken and ignores main-frame or third-party requests" in {
        val (_, transport) = makeHost(
          remotePolicy = WebViewRemoteRequestPolicy.leetCodeIframe(IO.raiseError(new AssertionError("should not fetch CSRF")))
        )
        val iframeGet = WebViewRemoteRequest(
          method = Method.GET,
          url = "https://leetcode.com/playground/shared/xyz",
          headers = Headers("X-Trace" -> "123"),
          body = Array.emptyByteArray,
          isMainFrame = false
        )
        val mainFrameReq = iframeGet.copy(isMainFrame = true)
        val otherDomainReq = iframeGet.copy(url = "https://example.com/playground/shared/xyz")

        for {
          intercepted <- transport.sendRemoteRequest(iframeGet)
          mainFrame   <- transport.sendRemoteRequest(mainFrameReq)
          otherDomain <- transport.sendRemoteRequest(otherDomainReq)
        } yield {
          mainFrame shouldBe None
          otherDomain shouldBe None

          val req = intercepted.value
          req.method shouldBe Method.GET
          req.headers.get(CIString("Referer")).value.head.value shouldBe "https://leetcode.com"
          req.headers.get(CIString("X-Trace")).value.head.value shouldBe "123"
          req.headers.get(CIString("X-CSRFToken")) shouldBe None
        }
      }
    }
  }
}
