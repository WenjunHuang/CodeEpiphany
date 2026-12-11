package com.wenjunhuang.codeepiphany.services.webview

import cats.effect.{ IO, Ref }
import cats.effect.testing.scalatest.AsyncIOSpec
import com.wenjunhuang.codeepiphany.model.CodeDojo
import com.wenjunhuang.codeepiphany.toolwindows.sidebar.solutions.leetcode.ArticleDetailPresenter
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

class LeetCodeArticleWebViewSpec extends AsyncFreeSpec with AsyncIOSpec with Matchers with OptionValues {

  private val darkTheme = WebViewThemeSnapshot(
    backgroundColor = new Color(30, 31, 34),
    foregroundColor = new Color(188, 190, 196),
    panelBackground = new Color(43, 45, 48),
    linkActiveForegroundColor = new Color(84, 138, 247),
    separatorColor = new Color(67, 69, 74),
    fontName = "JetBrains Mono",
    fontSize = 14,
    lineHeight = 1.4,
    bodyPadding = Some(WebViewPadding(4, 8, 4, 10)),
    overlayScrollbarStyle = "/* dark-article-scrollbar */"
  )

  private val lightTheme = WebViewThemeSnapshot(
    backgroundColor = new Color(255, 255, 255),
    foregroundColor = new Color(16, 16, 16),
    panelBackground = new Color(245, 246, 248),
    linkActiveForegroundColor = new Color(36, 112, 179),
    separatorColor = new Color(210, 210, 210),
    fontName = "Inter",
    fontSize = 13,
    lineHeight = 1.3,
    bodyPadding = None,
    overlayScrollbarStyle = "/* light-article-scrollbar */"
  )

  private def makeArticleHost(
    themeProvider: () => WebViewThemeSnapshot = () => darkTheme,
    onLinkClicked: String => Unit = _ => (),
    fetchCsrfToken: IO[String] = IO.pure("csrf-token-default")
  ): (WebViewDocumentHost, InMemoryWebViewTransport) = {
    val transport = new InMemoryWebViewTransport()
    val host = new WebViewDocumentHost(
      transport = transport,
      themeSnapshotProvider = themeProvider,
      onLinkClicked = onLinkClicked,
      remoteRequestPolicy = WebViewRemoteRequestPolicy.leetCodeIframe(fetchCsrfToken),
      initialDocument = WebViewDocument.LeetCodeArticle(None)
    )
    host.start()
    (host, transport)
  }

  private def extractJsConstant(html: String, constantName: String): String = {
    val pattern = s"""const\\s+$constantName\\s*=\\s*`([^`]*)`;""".r
    pattern.findFirstMatchIn(html).value.group(1)
  }

  private def decodeBase64Utf8(encoded: String): String =
    new String(Base64.getDecoder.decode(encoded), StandardCharsets.UTF_8)

  "LeetCode solution article WebView host" - {

    "article HTML template rendering and document preparation" - {
      "renders default empty article state with Base64 fallback content and no unresolved placeholders" in {
        IO {
          val (host, transport) = makeArticleHost()
          host.reload()

          transport.loadedPaths shouldBe List(WebViewDocumentHost.ArticleIndexPath)
          val response = transport.fetchRoute(WebViewDocumentHost.ArticleRoutePath)
          response.status shouldBe 200
          response.contentType should startWith("text/html")

          val html = response.bodyAsUtf8
          html should include("""href="/intellijStyle.css"""")
          html should not include WebViewDocumentHost.ArticleContentPlaceholder
          html should not include WebViewDocumentHost.ArticleDojoPlaceholder
          html should not include WebViewDocumentHost.ArticleIframePlaceholder

          decodeBase64Utf8(extractJsConstant(html, "content")) shouldBe WebViewDocumentHost.DefaultEmptyArticleContent
          decodeBase64Utf8(extractJsConstant(html, "codeDojo")) shouldBe ""
          decodeBase64Utf8(extractJsConstant(html, "getIframeUrl")) shouldBe ""
        }
      }

      "unescapes LeetCode global article content and round-trips Base64 UTF-8 payload through rendered HTML" in {
        IO {
          val (host, transport) = makeArticleHost()
          val rawGlobalContent =
            """# Two Sum\nUse \"hash map\" with \\backslash, \'quotes\', \u003cO(n)\u003e, \u4e2d\u6587, and octal \101."""
          val doc = ArticleDetailPresenter.toArticleDocument(rawGlobalContent, CodeDojo.LeetCode)

          host.setLeetCodeArticle(Some(doc))

          transport.loadedPaths shouldBe List(WebViewDocumentHost.ArticleIndexPath)
          val response = transport.fetchRoute("/leetCodeSolutionArticle/index.html?1700000001")
          response.status shouldBe 200

          val html = response.bodyAsUtf8
          decodeBase64Utf8(extractJsConstant(html, "content")) shouldBe
            "# Two Sum\nUse \"hash map\" with \\backslash, 'quotes', <O(n)>, 中文, and octal A."
          decodeBase64Utf8(extractJsConstant(html, "codeDojo")) shouldBe CodeDojo.LeetCode.value
          decodeBase64Utf8(extractJsConstant(html, "getIframeUrl")) shouldBe ""
        }
      }

      "preserves LeetCodeCN markdown and LaTeX escapes verbatim without unescaping" in {
        IO {
          val (host, transport) = makeArticleHost()
          val rawCnContent =
            "# 两数之和\n时间复杂度：$$O(n)$$，公式：$\\frac{1}{2}$，保留字面 `\\n` 与 `\\u003c`。"
          val doc = ArticleDetailPresenter.toArticleDocument(rawCnContent, CodeDojo.LeetCodeCN)

          host.setLeetCodeArticle(Some(doc))

          val html = transport.fetchRoute(WebViewDocumentHost.ArticleRoutePath).bodyAsUtf8
          decodeBase64Utf8(extractJsConstant(html, "content")) shouldBe rawCnContent
          decodeBase64Utf8(extractJsConstant(html, "codeDojo")) shouldBe CodeDojo.LeetCodeCN.value
        }
      }

      "handles null article content safely and encodes optional iframeUrl in Base64" in {
        IO {
          val (host, transport) = makeArticleHost()
          val emptyDoc          = ArticleDetailPresenter.toArticleDocument(null, CodeDojo.LeetCode)
          emptyDoc.markdownContent shouldBe ""

          host.setLeetCodeArticle(
            Some(
              LeetCodeArticleDocument(
                markdownContent = "## Approach",
                dojo = CodeDojo.LeetCode,
                iframeUrl = "https://leetcode.com/playground/shared/abc123/shared"
              )
            )
          )

          val html = transport.fetchRoute(WebViewDocumentHost.ArticleRoutePath).bodyAsUtf8
          decodeBase64Utf8(extractJsConstant(html, "content")) shouldBe "## Approach"
          decodeBase64Utf8(extractJsConstant(html, "codeDojo")) shouldBe "leetcode"
          decodeBase64Utf8(extractJsConstant(html, "getIframeUrl")) shouldBe
            "https://leetcode.com/playground/shared/abc123/shared"
        }
      }

      "updates served HTML across article switches and resets to empty state on None" in {
        IO {
          val (host, transport) = makeArticleHost()

          host.setLeetCodeArticle(Some(LeetCodeArticleDocument("# First", CodeDojo.LeetCode)))
          decodeBase64Utf8(
            extractJsConstant(transport.fetchRoute(WebViewDocumentHost.ArticleRoutePath).bodyAsUtf8, "content")
          ) shouldBe "# First"

          host.setLeetCodeArticle(Some(LeetCodeArticleDocument("# Second", CodeDojo.LeetCodeCN)))
          val secondHtml = transport.fetchRoute(WebViewDocumentHost.ArticleRoutePath).bodyAsUtf8
          decodeBase64Utf8(extractJsConstant(secondHtml, "content")) shouldBe "# Second"
          decodeBase64Utf8(extractJsConstant(secondHtml, "codeDojo")) shouldBe "leetcodecn"

          host.setLeetCodeArticle(None)
          val resetHtml = transport.fetchRoute(WebViewDocumentHost.ArticleRoutePath).bodyAsUtf8
          decodeBase64Utf8(extractJsConstant(resetHtml, "content")) shouldBe WebViewDocumentHost.DefaultEmptyArticleContent
          decodeBase64Utf8(extractJsConstant(resetHtml, "codeDojo")) shouldBe ""

          transport.loadedPaths shouldBe List.fill(3)(WebViewDocumentHost.ArticleIndexPath)
        }
      }

      "serves dark and light base theme CSS for articles without leaking challenge-description dojo rules" in {
        IO {
          val activeTheme       = new AtomicReference[WebViewThemeSnapshot](darkTheme)
          val (host, transport) = makeArticleHost(themeProvider = () => activeTheme.get())
          host.setLeetCodeArticle(Some(LeetCodeArticleDocument("# Solution", CodeDojo.LeetCode)))

          val darkCss = transport.fetchRoute(WebViewDocumentHost.StyleRoutePath).bodyAsUtf8
          darkCss should include("--darkMode: 1;")
          darkCss should include("font-family :JetBrains Mono,")
          darkCss should include("padding: 4px 8px 4px 10px;")
          darkCss should include("/* dark-article-scrollbar */")
          darkCss should not include ".problem-statement"
          darkCss should not include "#task-statement"
          darkCss should not include "#container pre"

          activeTheme.set(lightTheme)
          val lightCss = transport.fetchRoute(WebViewDocumentHost.StyleRoutePath).bodyAsUtf8
          lightCss should include("--darkMode: 0;")
          lightCss should include("background-color: rgba(255, 255, 255, 1.0);")
          lightCss should include("padding: 0;")
          lightCss should include("/* light-article-scrollbar */")
        }
      }

      "supports zoom, copy, style reload, viewer state, and link click callbacks on article host" in {
        IO {
          val clicked           = new java.util.concurrent.ConcurrentLinkedQueue[String]()
          val (host, transport) = makeArticleHost(onLinkClicked = url => clicked.add(url))

          host.zoomIn()
          host.zoomOut()
          host.actualZoom()
          host.reloadStyles()
          host.performCopy()
          transport.simulateViewerState(WebViewViewerState(zoom = 150.0, canZoomIn = true, canZoomOut = true))
          transport.simulateLinkClick("https://leetcode.com/problems/two-sum/")

          transport.executedScripts shouldBe List("zoomIn()", "zoomOut()", "actualZoom()", "reloadStyles()")
          transport.copyCount shouldBe 1
          host.zoom shouldBe 150.0
          clicked.poll() shouldBe "https://leetcode.com/problems/two-sum/"
        }
      }
    }

    "LeetCode iframe POST request header preservation" - {
      "preserves X-CSRFToken, Referer, Content-Type, original headers, and body bytes on non-empty GraphQL POST iframe requests" in {
        val payload = """{"operationName":"fetchPlayground","variables":{"uuid":"abc123"},"query":"query fetchPlayground { allPlaygroundCodes { code } }"}"""
        for {
          tokenRef <- Ref.of[IO, List[String]](List("csrf-first", "csrf-rotated"))
          fetchToken = tokenRef.modify {
            case head :: tail => (tail, head)
            case Nil          => (Nil, "csrf-exhausted")
          }
          (_, transport) = makeArticleHost(fetchCsrfToken = fetchToken)
          req1 = WebViewRemoteRequest(
            method = Method.POST,
            url = "https://leetcode.com/graphql",
            headers = Headers(
              "Referer"        -> "http://127.0.0.1:43210/leetCodeSolutionArticle/index.html",
              "X-Custom-Trace" -> "trace-1"
            ),
            body = payload.getBytes(StandardCharsets.UTF_8),
            isMainFrame = false
          )
          req2 = req1.copy(
            url = "https://LEETCODE.COM/GraphQL/",
            headers = Headers("X-Custom-Trace" -> "trace-2")
          )
          rewritten1Opt <- transport.sendRemoteRequest(req1)
          rewritten2Opt <- transport.sendRemoteRequest(req2)
          rewritten1     = rewritten1Opt.value
          rewritten2     = rewritten2Opt.value
          body1         <- rewritten1.bodyText.compile.string
          body2         <- rewritten2.bodyText.compile.string
        } yield {
          rewritten1.method shouldBe Method.POST
          body1 shouldBe payload
          rewritten1.headers.get(CIString("X-CSRFToken")).value.head.value shouldBe "csrf-first"
          rewritten1.headers.get(CIString("Referer")).value.toList.map(_.value) shouldBe List("https://leetcode.com")
          rewritten1.headers.get(CIString("X-Custom-Trace")).value.head.value shouldBe "trace-1"
          rewritten1.headers.get(CIString("Accept")).value.head.value should include("text/html")
          rewritten1.headers.get(CIString("Accept-Language")).value.head.value should include("en-US")
          rewritten1.headers.get[`Content-Type`].value.mediaType shouldBe MediaType.application.json

          rewritten2.method shouldBe Method.POST
          body2 shouldBe payload
          rewritten2.headers.get(CIString("X-CSRFToken")).value.head.value shouldBe "csrf-rotated"
          rewritten2.headers.get(CIString("Referer")).value.toList.map(_.value) shouldBe List("https://leetcode.com")
          rewritten2.headers.get(CIString("X-Custom-Trace")).value.head.value shouldBe "trace-2"
          rewritten2.headers.get[`Content-Type`].value.mediaType shouldBe MediaType.application.json
        }
      }

      "preserves Referer, caller headers, Content-Type, and body on non-GraphQL LeetCode POST iframe requests without fetching CSRF token" in {
        val payload = """{"lang":"scala","typed_code":"object Main","data_input":"1 2"}"""
        val (_, transport) = makeArticleHost(
          fetchCsrfToken = IO.raiseError(new AssertionError("CSRF token should not be fetched for non-GraphQL URL"))
        )
        val postReq = WebViewRemoteRequest(
          method = Method.POST,
          url = "https://leetcode.com/playground/api/runcode",
          headers = Headers(
            "Content-Type" -> "application/json",
            "Referer"      -> "http://localhost:50000/leetCodeSolutionArticle/index.html",
            "X-Requested"  -> "iframe-runner"
          ),
          body = payload.getBytes(StandardCharsets.UTF_8),
          isMainFrame = false
        )

        for {
          rewrittenOpt <- transport.sendRemoteRequest(postReq)
          rewritten     = rewrittenOpt.value
          body         <- rewritten.bodyText.compile.string
        } yield {
          rewritten.method shouldBe Method.POST
          body shouldBe payload
          rewritten.headers.get(CIString("Referer")).value.toList.map(_.value) shouldBe List("https://leetcode.com")
          rewritten.headers.get(CIString("X-Requested")).value.head.value shouldBe "iframe-runner"
          rewritten.headers.get(CIString("X-CSRFToken")) shouldBe None
          rewritten.headers.get[`Content-Type`].value.mediaType shouldBe MediaType.application.json
        }
      }

      "does not intercept main-frame POST requests or non-LeetCode iframe POST requests" in {
        val (_, transport) = makeArticleHost(
          fetchCsrfToken = IO.raiseError(new AssertionError("CSRF token should not be fetched for bypassed requests"))
        )
        val body = """{"query":"{ viewer }"}""".getBytes(StandardCharsets.UTF_8)
        val mainFramePost = WebViewRemoteRequest(
          method = Method.POST,
          url = "https://leetcode.com/graphql",
          body = body,
          isMainFrame = true
        )
        val leetCodeCnIframePost = WebViewRemoteRequest(
          method = Method.POST,
          url = "https://leetcode.cn/graphql/",
          body = body,
          isMainFrame = false
        )
        val externalIframePost = WebViewRemoteRequest(
          method = Method.POST,
          url = "https://example.org/graphql",
          body = body,
          isMainFrame = false
        )

        for {
          r1 <- transport.sendRemoteRequest(mainFramePost)
          r2 <- transport.sendRemoteRequest(leetCodeCnIframePost)
          r3 <- transport.sendRemoteRequest(externalIframePost)
        } yield {
          r1 shouldBe None
          r2 shouldBe None
          r3 shouldBe None
        }
      }
    }
  }
}
