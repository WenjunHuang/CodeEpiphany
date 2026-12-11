package com.wenjunhuang.codeepiphany.services.webview

import com.intellij.ide.ui.LafManagerListener
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.editor.colors.EditorColorsManager
import com.intellij.openapi.editor.colors.impl.AppEditorFontOptions
import com.intellij.openapi.util.Disposer
import com.intellij.ui.JBColor
import com.intellij.ui.jcef.*
import com.intellij.util.messages.MessageBusConnection
import com.intellij.util.ui.{ JBUI, UIUtil }
import com.wenjunhuang.codeepiphany.utils.{ isDebug, ResourceHttpServer }
import com.wenjunhuang.codeepiphany.utils.jcef.CefRemoteRequestHandler
import io.circe.parser.parse
import org.cef.browser.{ CefBrowser, CefFrame }
import org.cef.handler.{ CefLifeSpanHandlerAdapter, CefLoadHandlerAdapter }

import java.util.concurrent.atomic.{ AtomicBoolean, AtomicReference }
import javax.swing.JComponent

object IntelliJWebViewTheme {
  def snapshot(bodyPadding: Option[WebViewPadding] = None): WebViewThemeSnapshot = {
    val scheme      = EditorColorsManager.getInstance().getSchemeForCurrentUITheme
    val panelBg     = UIUtil.getPanelBackground
    val fontOptions = AppEditorFontOptions.getInstance().getState
    WebViewThemeSnapshot(
      backgroundColor = scheme.getDefaultBackground,
      foregroundColor = scheme.getDefaultForeground,
      panelBackground = panelBg,
      linkActiveForegroundColor = JBUI.CurrentTheme.Link.Foreground.ENABLED,
      separatorColor = JBColor.namedColor("Group.separatorColor", panelBg),
      fontName = scheme.getEditorFontName,
      fontSize = fontOptions.FONT_SIZE,
      lineHeight = fontOptions.LINE_SPACING,
      bodyPadding = bodyPadding,
      overlayScrollbarStyle = JBCefScrollbarsHelper.getOverlayScrollbarStyle
    )
  }
}

object JcefBrowserFactory {
  def createBrowser(initialUrl: Option[String] = None): JBCefBrowser = {
    val builder = JBCefBrowser.createBuilder()
    if isDebug then
      builder
        .setOffScreenRendering(false)
        .setEnableOpenDevToolsMenuItem(true)
    else builder.setOffScreenRendering(true)

    initialUrl.foreach(builder.setUrl)
    builder.build()
  }
}

/** Production [[WebViewTransport]] adapter wrapping [[JBCefBrowser]], [[ResourceHttpServer]],
  * and [[CefRemoteRequestHandler]]. Starts explicitly after construction via [[start]].
  */
final class JcefWebViewTransport(
  rootResourcePath: String = WebViewDocumentHost.DefaultRootResourcePath
) extends WebViewTransport
    with Disposable {

  private val myHttpServer   = new ResourceHttpServer(rootResourcePath, 0)
  private val callbacksRef   = new AtomicReference[Option[WebViewTransportCallbacks]](None)
  private val startedFlag    = new AtomicBoolean(false)
  private val browserCreated = new AtomicBoolean(false)
  private val disposedFlag   = new AtomicBoolean(false)

  @volatile
  private var myBusConnection: Option[MessageBusConnection] = None

  private val myLoadHandler = new CefLoadHandlerAdapter {
    override def onLoadEnd(browser: CefBrowser, frame: CefFrame, httpStatusCode: Int): Unit =
      if frame.isMain then
        executeScript("reloadStyles()")
        executeScript(s"window.sendInfo = function(info_text) {${myViewerStateJSQuery.inject("info_text")};}")
  }

  private val myRequestHandlerAdapter = CefRemoteRequestHandler.fromCallbacks(
    shouldIntercept = req => callbacksRef.get().exists(_.shouldInterceptRemote(req)),
    rewriteRequest = req =>
      callbacksRef.get() match {
        case Some(callbacks) => callbacks.rewriteRemoteRequest(req)
        case None =>
          WebViewDocumentHost.mergeRemoteRequest(req, org.http4s.Headers.empty)
      },
    onMainFrameLinkClick = url => callbacksRef.get().foreach(_.onLinkClicked(url))
  )

  private val myLifeSpanHandler = new CefLifeSpanHandlerAdapter {
    override def onBeforePopup(
      browser: CefBrowser,
      frame: CefFrame,
      target_url: String,
      target_frame_name: String
    ): Boolean = true
  }

  private lazy val myBrowser: JBCefBrowser = {
    browserCreated.set(true)
    val browser = JcefBrowserFactory.createBrowser()
    browser.getJBCefClient
      .addLoadHandler(myLoadHandler, browser.getCefBrowser)
      .addRequestHandler(myRequestHandlerAdapter, browser.getCefBrowser)
      .addLifeSpanHandler(myLifeSpanHandler, browser.getCefBrowser)
    browser.getJBCefClient
      .setProperty(JBCefClient.Properties.JS_QUERY_POOL_SIZE, 10)
    browser
  }

  private lazy val myViewerStateJSQuery: JBCefJSQuery = {
    val jsQuery = JBCefJSQuery.create(myBrowser.asInstanceOf[JBCefBrowserBase])
    Disposer.register(this, jsQuery)
    jsQuery.addHandler { (raw: String) =>
      parse(raw).flatMap(_.as[WebViewViewerState]).foreach { state =>
        callbacksRef.get().foreach(_.onViewerStateChanged(state))
      }
      JBCefJSQuery.Response(null)
    }
    jsQuery
  }

  override def start(callbacks: WebViewTransportCallbacks): Unit = {
    if startedFlag.compareAndSet(false, true) then {
      callbacksRef.set(Some(callbacks))
      myHttpServer.setRouteDispatcher(path => Some(callbacks.handleRoute(path)))
      myHttpServer.start()

      val connection = ApplicationManager.getApplication.getMessageBus.connect(this)
      connection.subscribe(EditorColorsManager.TOPIC, _ => reloadStylesIfBrowserReady())
      connection.subscribe(LafManagerListener.TOPIC, _ => reloadStylesIfBrowserReady())
      myBusConnection = Some(connection)
    }
  }

  def uiComponent: JComponent = myBrowser.getComponent

  def preferredFocusedComponent: JComponent =
    myBrowser.getCefBrowser.getUIComponent.asInstanceOf[JComponent]

  override def loadPath(indexPath: String): Unit = {
    val port = myHttpServer.getListeningPort.getOrElse(
      throw new IllegalStateException("Http Server not started")
    )
    myBrowser.loadURL(s"http://localhost:$port/${indexPath.stripPrefix("/")}?${System.currentTimeMillis()}")
  }

  override def executeScript(script: String): Unit =
    myBrowser.getCefBrowser.executeJavaScript(script, myBrowser.getCefBrowser.getURL, 0)

  override def performCopy(): Unit =
    myBrowser.getCefBrowser.getMainFrame.copy()

  override def dispose(): Unit = {
    if disposedFlag.compareAndSet(false, true) then {
      myBusConnection.foreach(_.disconnect())
      myBusConnection = None
      callbacksRef.set(None)
      if browserCreated.get() then {
        myBrowser.getJBCefClient.removeRequestHandler(myRequestHandlerAdapter, myBrowser.getCefBrowser)
        myBrowser.getJBCefClient.removeLifeSpanHandler(myLifeSpanHandler, myBrowser.getCefBrowser)
        myBrowser.getJBCefClient.removeLoadHandler(myLoadHandler, myBrowser.getCefBrowser)
        Disposer.dispose(myBrowser)
      }
      myHttpServer.stop()
    }
  }

  private def reloadStylesIfBrowserReady(): Unit =
    if browserCreated.get() && !disposedFlag.get() then executeScript("reloadStyles()")
}
