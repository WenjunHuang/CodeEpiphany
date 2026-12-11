package com.wenjunhuang.codeepiphany.services.submission

import cats.effect.IO
import com.intellij.openapi.application.{ ApplicationManager, ModalityState }
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.{ DialogBuilder, DialogWrapper }
import com.intellij.openapi.util.Disposer
import com.intellij.ui.jcef.{ JBCefBrowserBase, JBCefCookie, JBCefJSQuery }
import com.wenjunhuang.codeepiphany.PluginBundle
import com.wenjunhuang.codeepiphany.services.http.{ CookieStore, HttpClientManager }
import com.wenjunhuang.codeepiphany.services.webview.{ IntelliJWebViewTheme, JcefBrowserFactory, WebViewThemeSnapshot }
import com.wenjunhuang.codeepiphany.utils.ResourceHttpServer
import com.wenjunhuang.codeepiphany.utils.syntax.*
import org.cef.browser.{ CefBrowser, CefFrame }
import org.cef.handler.CefLoadHandlerAdapter
import org.cef.network.CefRequest

import java.net.HttpCookie
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicBoolean

object BrowserVerificationDialog {

  def show(
    project: Project,
    request: BrowserVerificationRequest,
    cookieStore: CookieStore = HttpClientManager
  ): IO[String] = {
    val loadCookies: IO[List[HttpCookie]] = request.pageSource match {
      case VerificationPageSource.RemoteUrl(_, cookieHost) =>
        cookieStore.getCookiesForHost(cookieHost)
      case VerificationPageSource.LocalResource(_, _) =>
        IO.pure(Nil)
    }

    loadCookies.flatMap { cookies =>
      IO.async_[String] { cb =>
        val completed = new AtomicBoolean(false)
        def completeOnce(result: Either[Throwable, String]): Unit =
          if completed.compareAndSet(false, true) then cb(result)

        val dialog           = DialogBuilder(project)
        val browserComponent = JcefBrowserFactory.createBrowser()
        val jsQuery          = JBCefJSQuery.create(browserComponent.asInstanceOf[JBCefBrowserBase])

        Disposer.register(dialog, browserComponent)
        Disposer.register(browserComponent, jsQuery)

        try {
          val maybeServer = request.pageSource match {
            case VerificationPageSource.LocalResource(rootResourcePath, _) =>
              val server = ResourceHttpServer(rootResourcePath, 0)
              Disposer.register(dialog, () => server.stop())
              server.start()
              Some(server)
            case VerificationPageSource.RemoteUrl(_, _) =>
              None
          }

          val targetUrl = request.pageSource match {
            case VerificationPageSource.RemoteUrl(url, _) => url
            case VerificationPageSource.LocalResource(_, entryPath) =>
              val port = maybeServer
                .flatMap(_.getListeningPort)
                .getOrElse(throw new IllegalStateException("Http Server not started"))
              val normalizedEntry = entryPath.stripPrefix("/")
              s"http://localhost:$port/$normalizedEntry"
          }

          val themeSnapshot = IntelliJWebViewTheme.snapshot()
          val themeContext = VerificationThemeContext(
            panelBackgroundRgba = WebViewThemeSnapshot.webRgba(themeSnapshot.panelBackground, 1.0),
            isDarkMode = themeSnapshot.isDarkMode
          )

          jsQuery.addHandler { (payload: String) =>
            ApplicationManager.getApplication.invokeLater(
              { () =>
                if completed.compareAndSet(false, true) then {
                  if !dialog.getDialogWrapper.isDisposed then
                    dialog.getDialogWrapper.close(DialogWrapper.OK_EXIT_CODE, true)
                  cb(Right(payload))
                }
              },
              ModalityState.any()
            )
            JBCefJSQuery.Response(null)
          }

          val loadHandler = new CefLoadHandlerAdapter {
            override def onLoadStart(
              browser: CefBrowser,
              frame: CefFrame,
              transitionType: CefRequest.TransitionType
            ): Unit = {
              if frame.isMain && request.hideUntilLoaded then
                ApplicationManager.getApplication.invokeLater(
                  () => browserComponent.getComponent.setVisible(false),
                  ModalityState.any()
                )
            }

            override def onLoadEnd(browser: CefBrowser, frame: CefFrame, httpStatusCode: Int): Unit = {
              if frame.isMain then {
                val script = request.buildInjectionScript(themeContext, jsQuery.inject)
                browser.executeJavaScript(script, browser.getURL, 0)
                if request.hideUntilLoaded then
                  ApplicationManager.getApplication.invokeLater(
                    () => browserComponent.getComponent.setVisible(true),
                    ModalityState.any()
                  )
              }
            }
          }

          browserComponent.getJBCefClient.addLoadHandler(loadHandler, browserComponent.getCefBrowser)
          Disposer.register(
            browserComponent,
            () => browserComponent.getJBCefClient.removeLoadHandler(loadHandler, browserComponent.getCefBrowser)
          )

          request.pageSource match {
            case VerificationPageSource.RemoteUrl(url, cookieHost) =>
              cookies.foreach { cookie =>
                val jbcefCookie =
                  JBCefCookie(cookie.getName, cookie.getValue, cookieHost.toString, "/", true, false)
                browserComponent.getJBCefCookieManager
                  .setCookie(url, jbcefCookie)
                  .cancel(true)
              }
            case VerificationPageSource.LocalResource(_, _) => ()
          }

          browserComponent.getComponent.setBackground(themeSnapshot.panelBackground)
          dialog.centerPanel(browserComponent.getComponent)
          dialog.setTitle(PluginBundle.message(request.titleKey))
          dialog.addCancelAction()
          dialog.getDialogWrapper.setSize(request.width, request.height)

          browserComponent.loadURL(targetUrl)

          if !dialog.showAndGet() then
            completeOnce(Left(new CancellationException(PluginBundle.message(request.cancelledKey))))
        } catch {
          case e: Throwable =>
            Disposer.dispose(dialog)
            completeOnce(Left(e))
        }
      }.evalOnEDTDefault()
    }
  }
}
