package com.wenjunhuang.codeepiphany.services.webview

import cats.effect.IO
import com.wenjunhuang.codeepiphany.model.CodeDojo
import com.wenjunhuang.codeepiphany.model.CodeDojo.{ AtCoder, CodeForces, LuoGu }
import com.wenjunhuang.codeepiphany.services.webview.WebViewThemeSnapshot.webRgba
import org.http4s.{ Headers, MediaType, Request, Uri }
import org.http4s.headers.`Content-Type`
import org.typelevel.ci.CIString

import java.nio.charset.StandardCharsets
import java.util.Base64
import java.util.concurrent.atomic.{ AtomicBoolean, AtomicReference }
import java.util.regex.{ Matcher, Pattern }
import scala.util.Using

final case class ChallengeDescriptionDocument(
  contentHtml: String,
  customCss: String,
  dojo: CodeDojo
)

final case class LeetCodeArticleDocument(
  markdownContent: String,
  dojo: CodeDojo,
  iframeUrl: String = ""
)

enum WebViewDocument(val indexPath: String) {
  case ChallengeDescription(document: Option[ChallengeDescriptionDocument])
      extends WebViewDocument(WebViewDocumentHost.DescriptionIndexPath)
  case LeetCodeArticle(document: Option[LeetCodeArticleDocument])
      extends WebViewDocument(WebViewDocumentHost.ArticleIndexPath)
}

trait WebViewRemoteRequestPolicy {
  def shouldIntercept(request: WebViewRemoteRequest): Boolean
  def extraHeaders(request: WebViewRemoteRequest): IO[Headers]
}

object WebViewRemoteRequestPolicy {
  val PassThrough: WebViewRemoteRequestPolicy = new WebViewRemoteRequestPolicy {
    override def shouldIntercept(request: WebViewRemoteRequest): Boolean = false
    override def extraHeaders(request: WebViewRemoteRequest): IO[Headers] = IO.pure(Headers.empty)
  }

  def leetCodeIframe(fetchCsrfToken: IO[String]): WebViewRemoteRequestPolicy =
    new WebViewRemoteRequestPolicy {
      private val baseHeaders: Headers = Headers(
        "Referer" -> "https://leetcode.com",
        "Accept" -> "text/html,application/xhtml+xml,application/xml;q=1.9,image/avif,image/webp,image/apng,*/*;q=0.8,application/signed-exchange;v=b3;q=0.7",
        "Accept-Language" -> "en-US,en;q=0.9,zh-CN;q=0.8,zh;q=0.7,de;q=0.6"
      )

      override def shouldIntercept(request: WebViewRemoteRequest): Boolean =
        !request.isMainFrame && CIString(request.url).contains(CodeDojo.LeetCode.domain)

      override def extraHeaders(request: WebViewRemoteRequest): IO[Headers] = {
        val url = CIString(request.url)
        if url.contains(CodeDojo.LeetCode.domain) then
          if url.contains(CIString("graphql")) then
            fetchCsrfToken.map { csrfToken =>
              baseHeaders ++ Headers("X-CSRFToken" -> csrfToken, `Content-Type`(MediaType.application.json))
            }
          else IO.pure(baseHeaders)
        else IO.pure(Headers.empty)
      }
    }
}

/** Deep WebView document host owning HTML template rendering, theme-variable CSS generation,
  * custom dojo CSS merging, dojo KaTeX/MathJax header injection, route dispatch, and remote
  * request header rewriting behind the [[WebViewTransport]] seam.
  */
final class WebViewDocumentHost(
  private val transport: WebViewTransport,
  private val themeSnapshotProvider: () => WebViewThemeSnapshot,
  private val onLinkClicked: String => Unit = _ => (),
  private val remoteRequestPolicy: WebViewRemoteRequestPolicy = WebViewRemoteRequestPolicy.PassThrough,
  initialDocument: WebViewDocument = WebViewDocument.ChallengeDescription(None),
  rootResourcePath: String = WebViewDocumentHost.DefaultRootResourcePath,
  private val resourceLoader: String => Option[Array[Byte]] = WebViewDocumentHost.classpathResourceLoader
) {
  private val normalizedRoot: String = rootResourcePath.stripPrefix("/").stripSuffix("/")
  private val documentRef            = new AtomicReference[WebViewDocument](initialDocument)
  private val viewerStateRef         = new AtomicReference[WebViewViewerState](WebViewViewerState())
  private val startedFlag            = new AtomicBoolean(false)

  /** Explicitly attaches route and interaction callbacks and starts the underlying transport. */
  def start(): Unit = {
    if startedFlag.compareAndSet(false, true) then
      transport.start(
        WebViewTransportCallbacks(
          handleRoute = handleRoute,
          shouldInterceptRemote = shouldInterceptRemoteRequest,
          rewriteRemoteRequest = rewriteRemoteRequest,
          onLinkClicked = onLinkClicked,
          onViewerStateChanged = state => viewerStateRef.set(state)
        )
      )
  }

  def isStarted: Boolean = startedFlag.get()

  def currentDocument: WebViewDocument = documentRef.get()

  def setDocument(document: WebViewDocument): Unit = {
    documentRef.set(document)
    transport.loadPath(document.indexPath)
  }

  def setChallengeDescription(document: Option[ChallengeDescriptionDocument]): Unit =
    setDocument(WebViewDocument.ChallengeDescription(document))

  def setLeetCodeArticle(document: Option[LeetCodeArticleDocument]): Unit =
    setDocument(WebViewDocument.LeetCodeArticle(document))

  def reload(): Unit =
    transport.loadPath(documentRef.get().indexPath)

  def handleRoute(rawPath: String): WebViewRouteResponse = {
    val path = WebViewDocumentHost.normalizeRoutePath(rawPath)
    path match {
      case WebViewDocumentHost.StyleRoutePath =>
        val css = renderCurrentCss()
        WebViewRouteResponse.okUtf8("text/css; charset=UTF-8", css)

      case WebViewDocumentHost.DescriptionRoutePath =>
        renderChallengeDescriptionHtml()

      case WebViewDocumentHost.ArticleRoutePath =>
        renderLeetCodeArticleHtml()

      case other =>
        serveStaticResource(other)
    }
  }

  def shouldInterceptRemoteRequest(request: WebViewRemoteRequest): Boolean =
    remoteRequestPolicy.shouldIntercept(request)

  def rewriteRemoteRequest(request: WebViewRemoteRequest): IO[Request[IO]] =
    remoteRequestPolicy.extraHeaders(request).flatMap { extraHeaders =>
      WebViewDocumentHost.mergeRemoteRequest(request, extraHeaders)
    }

  def viewerState: WebViewViewerState = viewerStateRef.get()
  def zoom: Double                    = viewerStateRef.get().zoom
  def zoom_=(value: Double): Unit     = transport.executeScript(s"setZoom($value)")
  def zoomIn(): Unit                  = transport.executeScript("zoomIn()")
  def zoomOut(): Unit                 = transport.executeScript("zoomOut()")
  def canZoomIn: Boolean              = viewerStateRef.get().canZoomIn
  def canZoomOut: Boolean             = viewerStateRef.get().canZoomOut
  def actualZoom(): Unit              = transport.executeScript("actualZoom()")
  def reloadStyles(): Unit            = transport.executeScript("reloadStyles()")
  def performCopy(): Unit             = transport.performCopy()

  def dispose(): Unit =
    transport.dispose()

  private def renderCurrentCss(): String = {
    val theme = themeSnapshotProvider()
    documentRef.get() match {
      case WebViewDocument.ChallengeDescription(Some(doc)) =>
        WebViewDocumentHost.renderDescriptionCss(theme, Some(doc.dojo), doc.customCss)
      case WebViewDocument.ChallengeDescription(None) =>
        WebViewDocumentHost.renderDescriptionCss(theme, None, "")
      case WebViewDocument.LeetCodeArticle(_) =>
        WebViewDocumentHost.renderBaseCss(theme)
    }
  }

  private def renderChallengeDescriptionHtml(): WebViewRouteResponse = {
    val templatePath = resourcePathFor(WebViewDocumentHost.DescriptionIndexPath)
    loadUtf8Resource(templatePath) match {
      case None =>
        WebViewRouteResponse.notFound(s"Template not found: ${WebViewDocumentHost.DescriptionIndexPath}")
      case Some(template) =>
        val maybeDoc = documentRef.get() match {
          case WebViewDocument.ChallengeDescription(doc) => doc
          case _                                         => None
        }
        val rendered = WebViewDocumentHost.renderTemplate(
          template,
          Map(
            WebViewDocumentHost.DescriptionContentPlaceholder ->
              maybeDoc.map(_.contentHtml).getOrElse(WebViewDocumentHost.DefaultEmptyDescriptionHtml),
            WebViewDocumentHost.ExtraHeaderPlaceholder ->
              maybeDoc.map(doc => WebViewDocumentHost.dojoHeaderFor(doc.dojo)).getOrElse("")
          )
        )
        WebViewRouteResponse.okUtf8("text/html; charset=UTF-8", rendered)
    }
  }

  private def renderLeetCodeArticleHtml(): WebViewRouteResponse = {
    val templatePath = resourcePathFor(WebViewDocumentHost.ArticleIndexPath)
    loadUtf8Resource(templatePath) match {
      case None =>
        WebViewRouteResponse.notFound(s"Template not found: ${WebViewDocumentHost.ArticleIndexPath}")
      case Some(template) =>
        val maybeDoc = documentRef.get() match {
          case WebViewDocument.LeetCodeArticle(doc) => doc
          case _                                    => None
        }
        val contentBase64 = encodeBase64Utf8(
          maybeDoc.map(_.markdownContent).getOrElse(WebViewDocumentHost.DefaultEmptyArticleContent)
        )
        val dojoBase64 = encodeBase64Utf8(
          maybeDoc.map(_.dojo.value).getOrElse("")
        )
        val iframeUrlBase64 = encodeBase64Utf8(
          maybeDoc.map(_.iframeUrl).getOrElse("")
        )
        val rendered = WebViewDocumentHost.renderTemplate(
          template,
          Map(
            WebViewDocumentHost.ArticleContentPlaceholder -> contentBase64,
            WebViewDocumentHost.ArticleDojoPlaceholder    -> dojoBase64,
            WebViewDocumentHost.ArticleIframePlaceholder  -> iframeUrlBase64
          )
        )
        WebViewRouteResponse.okUtf8("text/html; charset=UTF-8", rendered)
    }
  }

  private def serveStaticResource(normalizedPath: String): WebViewRouteResponse = {
    val relative = normalizedPath.stripPrefix("/")
    if relative.isEmpty || relative.split("/").contains("..") then WebViewRouteResponse.notFound()
    else
      resourceLoader(resourcePathFor(relative)) match {
        case None => WebViewRouteResponse.notFound()
        case Some(bytes) =>
          WebViewRouteResponse.ok(WebViewDocumentHost.mimeTypeForPath(relative), bytes)
      }
  }

  private def resourcePathFor(relativePath: String): String =
    if normalizedRoot.isEmpty then relativePath
    else s"$normalizedRoot/$relativePath"

  private def loadUtf8Resource(fullPath: String): Option[String] =
    resourceLoader(fullPath).map(bytes => new String(bytes, StandardCharsets.UTF_8))

  private def encodeBase64Utf8(value: String): String =
    Base64.getEncoder.encodeToString(value.getBytes(StandardCharsets.UTF_8))
}

object WebViewDocumentHost {
  val DefaultRootResourcePath: String = "webview"

  val StyleRoutePath: String       = "/intellijStyle.css"
  val DescriptionIndexPath: String = "challengeDescription/index.html"
  val DescriptionRoutePath: String = s"/$DescriptionIndexPath"
  val ArticleIndexPath: String     = "leetCodeSolutionArticle/index.html"
  val ArticleRoutePath: String     = s"/$ArticleIndexPath"

  val DefaultEmptyDescriptionHtml: String = "No challenge selected 🌟"
  val DefaultEmptyArticleContent: String  = "No article selected 🌟"

  val DescriptionContentPlaceholder: String = "<!--descriptionContent-->"
  val ExtraHeaderPlaceholder: String        = "<!--extraHeader-->"
  val ArticleContentPlaceholder: String     = "{{articleContent}}"
  val ArticleDojoPlaceholder: String        = "{{codeDojo}}"
  val ArticleIframePlaceholder: String      = "{{getIframeUrl}}"

  def classpathResourceLoader(resourcePath: String): Option[Array[Byte]] = {
    val classLoader = Option(Thread.currentThread().getContextClassLoader)
      .getOrElse(getClass.getClassLoader)
    Option(classLoader.getResource(resourcePath))
      .orElse(Option(getClass.getClassLoader.getResource(resourcePath)))
      .map { url =>
        Using.resource(url.openStream())(_.readAllBytes())
      }
  }

  def normalizeRoutePath(rawPath: String): String = {
    val withoutFragment = rawPath.indexOf('#') match {
      case -1 => rawPath
      case i  => rawPath.substring(0, i)
    }
    val withoutQuery = withoutFragment.indexOf('?') match {
      case -1 => withoutFragment
      case i  => withoutFragment.substring(0, i)
    }
    if withoutQuery.startsWith("/") then withoutQuery else s"/$withoutQuery"
  }

  /** Performs single-pass placeholder substitution without re-expanding replacement text. */
  def renderTemplate(template: String, replacements: Map[String, String]): String = {
    if replacements.isEmpty then template
    else {
      val pattern = Pattern.compile(replacements.keys.map(Pattern.quote).mkString("|"))
      val matcher = pattern.matcher(template)
      val sb      = new StringBuffer(template.length)
      while matcher.find() do {
        val key         = matcher.group()
        val replacement = replacements.getOrElse(key, key)
        matcher.appendReplacement(sb, Matcher.quoteReplacement(replacement))
      }
      matcher.appendTail(sb)
      sb.toString
    }
  }

  def renderBaseCss(theme: WebViewThemeSnapshot): String = {
    val padding = theme.bodyPadding.map(_.cssValue).getOrElse("0")
    s"""
       |:root{
       |   --darkMode: ${if theme.isDarkMode then 1 else 0};
       |}
       |body {
       |    line-height: ${theme.lineHeight};
       |    min-height: 100%;
       |    position: relative;
       |    background-color: ${webRgba(theme.backgroundColor)};
       |    font-family :${theme.fontName},-apple-system,BlinkMacSystemFont,Segoe UI,Helvetica,Arial,sans-serif,Apple Color Emoji,Segoe UI Emoji;
       |    font-size: ${theme.fontSize}px;
       |    padding: $padding;
       |    color: ${webRgba(theme.foregroundColor)};
       |}
       |
       |a {
       |  color: ${webRgba(theme.linkActiveForegroundColor)}
       |}
       |
       |table td, table th {
       |    border: 1px solid ${webRgba(theme.separatorColor)};
       |}
       |
       |hr {
       |    background-color: ${webRgba(theme.separatorColor)};
       |}
       |
       |kbd, tr {
       |    border: 1px solid ${webRgba(theme.separatorColor)};
       |}
       |
       |blockquote {
       |    border-left: 2px solid ${webRgba(theme.linkActiveForegroundColor, 0.4)}
       |}
       |
       |blockquote, code, pre {
       |    overflow: auto;
       |    background-color: ${webRgba(theme.panelBackground)}
       |}
       |
       |${theme.overlayScrollbarStyle}
     """.stripMargin
  }

  def renderDescriptionCss(
    theme: WebViewThemeSnapshot,
    dojo: Option[CodeDojo],
    customCss: String = ""
  ): String = {
    val dojoCss = dojo.map(DojoDescriptionStyles.styleFor(_, theme)).getOrElse("")
    val combined =
      s"""
         |${renderBaseCss(theme)}
         |
         |$dojoCss
         |""".stripMargin
    if customCss.isEmpty then combined
    else s"$combined\n$customCss"
  }

  def dojoHeaderFor(codeDojo: CodeDojo): String =
    codeDojo match {
      case CodeForces => codeForcesHeader
      case AtCoder    => atCoderHeader
      case LuoGu      => luoGuHeader
      case _          => ""
    }

  /** Builds an http4s [[Request]] from an intercepted WebView remote request, merging `extraHeaders`
    * onto both empty-body requests and requests with non-empty POST bodies.
    */
  def mergeRemoteRequest(request: WebViewRemoteRequest, extraHeaders: Headers): IO[Request[IO]] =
    IO.fromEither(Uri.fromString(request.url)).map { uri =>
      val baseRequest =
        if request.body.isEmpty then Request[IO](method = request.method, uri = uri)
        else Request[IO](method = request.method, uri = uri).withEntity(request.body)

      val withOriginalHeaders =
        if request.headers.headers.isEmpty then baseRequest
        else baseRequest.putHeaders(request.headers)

      if extraHeaders.headers.isEmpty then withOriginalHeaders
      else withOriginalHeaders.putHeaders(extraHeaders)
    }

  def mimeTypeForPath(path: String): String =
    path.toLowerCase match {
      case p if p.endsWith(".html")                         => "text/html"
      case p if p.endsWith(".css")                          => "text/css"
      case p if p.endsWith(".js")                           => "application/javascript"
      case p if p.endsWith(".json")                         => "application/json"
      case p if p.endsWith(".png")                          => "image/png"
      case p if p.endsWith(".jpg") || p.endsWith(".jpeg")   => "image/jpeg"
      case p if p.endsWith(".gif")                          => "image/gif"
      case p if p.endsWith(".svg")                          => "image/svg+xml"
      case p if p.endsWith(".ico")                          => "image/x-icon"
      case p if p.endsWith(".ttf")                          => "font/ttf"
      case p if p.endsWith(".woff")                         => "font/woff"
      case p if p.endsWith(".woff2")                        => "font/woff2"
      case p if p.endsWith(".eot")                          => "application/vnd.ms-fontobject"
      case p if p.endsWith(".otf")                          => "font/otf"
      case p if p.endsWith(".xml")                          => "application/xml"
      case p if p.endsWith(".txt")                          => "text/plain"
      case p if p.endsWith(".md")                           => "text/markdown"
      case p if p.endsWith(".pdf")                          => "application/pdf"
      case p if p.endsWith(".zip")                          => "application/zip"
      case p if p.endsWith(".tar")                          => "application/x-tar"
      case p if p.endsWith(".gz")                           => "application/gzip"
      case _                                                => "application/octet-stream"
    }

  private val codeForcesHeader: String =
    // language=HTML
    """
      |<script type="text/javascript" src="https://codeforces.com/mathjax.codeforces.org/MathJax.js?config=TeX-AMS_HTML-full"></script>
      |<script type="text/javascript">
      |    window.MathJax = {
      |      tex2jax: {
      |        inlineMath: [['$$$','$$$']], 
      |        displayMath: [['$$$$$$','$$$$$$']]
      |      }
      |    };
      |</script>
      |""".stripMargin

  private val atCoderHeader: String =
    // language=HTML
    """
      |<script type="text/javascript" src="atcoder/jquery-1.9.1.min.js"></script>
      |<script>
      |$(function(){$('var').each(function(){var html=$(this).html().replace(/<sub>/g,'_{').replace(/<\/sub>/g,'}');$(this).html('\\('+html+'\\)');});});
      |var katexOptions = {
      |	delimiters: [
      |		{left: "$$", right: "$$", display: true},
      |		{left: "\\(", right: "\\)", display: false},
      |		{left: "\\[", right: "\\]", display: true}
      |	],
      | ignoredTags: ["script", "noscript", "style", "textarea", "code", "option"],
      |	ignoredClasses: ["prettyprint", "source-code-for-copy"],
      |	throwOnError: false
      |};
      |document.addEventListener("DOMContentLoaded", function() { renderMathInElement(document.body, katexOptions);});
      |var LANG = "en";
      |// local storage
      |function setLS(key, val) {
      |  try {
      |    localStorage.setItem(key, JSON.stringify(val));
      |  } catch(error) {
      |    console.log(error);
      |  }
      |}
      |function getLS(key) {
      |  var val = localStorage.getItem(key);
      |  return val?JSON.parse(val):val;
      |}
      |function delLS(key) {
      |  localStorage.removeItem(key);
      |}
      |</script>
      |""".stripMargin

  private val luoGuHeader: String =
    // language=html
    """
    |<script>
    |document.addEventListener("DOMContentLoaded", function() {
    |    renderMathInElement(document.body, {
    |      // customised options
    |      // • auto-render specific keys, e.g.:
    |      delimiters: [
    |          {left: '$$', right: '$$', display: true},
    |          {left: '$', right: '$', display: false},
    |          {left: '\\(', right: '\\)', display: false},
    |          {left: '\\[', right: '\\]', display: true}
    |      ],
    |      // • rendering keys, e.g.:
    |      throwOnError : false
    |    });
    |});
    |</script>
    |""".stripMargin
}
