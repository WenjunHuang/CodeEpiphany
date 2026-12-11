package com.wenjunhuang.codeepiphany.utils

import com.intellij.openapi.application.ex.ApplicationManagerEx
import com.intellij.openapi.diagnostic.Logger
import com.sun.net.httpserver.{ HttpExchange, HttpHandler, HttpServer }
import com.wenjunhuang.codeepiphany.services.webview.{ WebViewDocumentHost, WebViewRouteResponse }
import org.apache.commons.io.IOUtils

import java.net.{ InetSocketAddress, URL }
import java.nio.charset.StandardCharsets
import java.util.concurrent.{ ConcurrentHashMap, Executor }
import java.util.concurrent.atomic.AtomicReference
import scala.util.Using

class ResourceHttpServer(
  private val myRootResourcePath: String,
  private val myPort: Int,
  private val executorProvider: () => Executor = ResourceHttpServer.defaultExecutor
) {
  private val myLogger   = Logger.getInstance(classOf[ResourceHttpServer])
  private val serverLock = new Object

  @volatile
  private var server: Option[HttpServer] = None

  private val staticRoutes: ConcurrentHashMap[String, WebViewRouteResponse]        = new ConcurrentHashMap()
  private val dynamicRoutes: ConcurrentHashMap[String, () => WebViewRouteResponse] = new ConcurrentHashMap()
  private val routeDispatcher: AtomicReference[Option[String => Option[WebViewRouteResponse]]] =
    new AtomicReference(None)

  def getResourcePath: String = myRootResourcePath

  def getListeningPort: Option[Int] = server.map(_.getAddress.getPort)

  def setRouteDispatcher(dispatcher: String => Option[WebViewRouteResponse]): Unit =
    routeDispatcher.set(Some(dispatcher))

  def clearRouteDispatcher(): Unit =
    routeDispatcher.set(None)

  def addRoute(path: String, handler: () => WebViewRouteResponse): Unit = {
    dynamicRoutes.put(normalizePath(path), handler)
    ()
  }

  def addTemplateResponse(
    path: String,
    contentTemplatePath: String,
    contentType: String,
    variableProvider: () => Map[String, String | (() => String)] = () => Map.empty
  ): Unit = {
    val templateUrl = getClass.getClassLoader.getResource(s"$myRootResourcePath/$contentTemplatePath")
    if (templateUrl == null) {
      myLogger.error(s"Template not found: $contentTemplatePath")
      return
    }

    addCustomResponse(
      path,
      () => {
        val template = Using.resource(templateUrl.openStream()) { in =>
          new String(in.readAllBytes(), StandardCharsets.UTF_8)
        }
        val resolved = variableProvider().map { case (key, value) =>
          val text = value match {
            case str: String          => str
            case func: (() => String) => func()
          }
          key -> text
        }
        WebViewDocumentHost.renderTemplate(template, resolved).getBytes(StandardCharsets.UTF_8)
      },
      contentType
    )
  }

  def addCustomResponse(path: String, content: Array[Byte], contentType: String): Unit = {
    staticRoutes.put(normalizePath(path), WebViewRouteResponse.ok(contentType, content))
    ()
  }

  def addCustomResponse(path: String, contentGenerator: () => Array[Byte], contentType: String): Unit = {
    dynamicRoutes.put(normalizePath(path), () => WebViewRouteResponse.ok(contentType, contentGenerator()))
    ()
  }

  def resolveRoute(rawPath: String): Option[WebViewRouteResponse] = {
    val requestPath = normalizePath(rawPath)
    Option(dynamicRoutes.get(requestPath))
      .map(_())
      .orElse(Option(staticRoutes.get(requestPath)))
      .orElse(routeDispatcher.get().flatMap(_(requestPath)))
  }

  private def normalizePath(path: String): String =
    WebViewDocumentHost.normalizeRoutePath(path)

  private class FileHandler extends HttpHandler {
    override def handle(exchange: HttpExchange): Unit = {
      Using.resource(exchange) { ex =>
        try {
          val requestPath = normalizePath(ex.getRequestURI.getPath)
          resolveRoute(requestPath) match {
            case Some(response) =>
              writeResponse(ex, response)
            case None =>
              serveClasspathResource(ex, requestPath)
          }
        } catch {
          case e: Throwable =>
            myLogger.error(s"Error handling request for ${ex.getRequestURI}", e)
            sendError(ex, 500, "Internal Server Error")
        }
      }
    }

    private def writeResponse(exchange: HttpExchange, response: WebViewRouteResponse): Unit = {
      exchange.getResponseHeaders.set("Content-Type", response.contentType)
      if response.body.isEmpty then exchange.sendResponseHeaders(response.status, -1)
      else {
        exchange.sendResponseHeaders(response.status, response.body.length.toLong)
        exchange.getResponseBody.write(response.body)
      }
    }

    private def serveClasspathResource(exchange: HttpExchange, requestPath: String): Unit = {
      val resourcePath = requestPath.stripPrefix("/")
      if resourcePath.isEmpty || resourcePath.split("/").contains("..") then
        sendError(exchange, 404, "Resource not found")
      else {
        val fullResourcePath =
          if myRootResourcePath.endsWith("/") then myRootResourcePath + resourcePath
          else s"$myRootResourcePath/$resourcePath"

        Option(getClass.getClassLoader.getResource(fullResourcePath)) match {
          case None      => sendError(exchange, 404, "Resource not found")
          case Some(url) => handleResource(exchange, url)
        }
      }
    }

    private def handleResource(exchange: HttpExchange, resourceUrl: URL): Unit = {
      val connection    = resourceUrl.openConnection()
      val contentLength = connection.getContentLength
      val contentType   = WebViewDocumentHost.mimeTypeForPath(resourceUrl.getPath)

      exchange.getResponseHeaders.set("Content-Type", contentType)

      if contentLength >= 0 then exchange.sendResponseHeaders(200, contentLength.toLong)
      else exchange.sendResponseHeaders(200, 0)

      Using.resources(connection.getInputStream, exchange.getResponseBody) { (in, out) =>
        IOUtils.copy(in, out, 4096)
      }
    }

    private def sendError(exchange: HttpExchange, code: Int, message: String): Unit = {
      val response = message.getBytes(StandardCharsets.UTF_8)
      exchange.getResponseHeaders.set("Content-Type", "text/plain; charset=UTF-8")
      exchange.sendResponseHeaders(code, response.length.toLong)
      exchange.getResponseBody.write(response)
    }
  }

  def start(): Unit = serverLock.synchronized {
    server match {
      case None =>
        val newServer = HttpServer.create(new InetSocketAddress("127.0.0.1", myPort), 0)
        newServer.createContext("/", new FileHandler)
        newServer.setExecutor(executorProvider())
        newServer.start()
        server = Some(newServer)
      case Some(_) => ()
    }
  }

  def stop(): Unit = serverLock.synchronized {
    server.foreach(_.stop(0))
    server = None
  }
}

object ResourceHttpServer {
  private def defaultExecutor(): Executor =
    Option(ApplicationManagerEx.getApplicationEx) match {
      case Some(app) => (command: Runnable) => app.executeOnPooledThread(command)
      case None      => null
    }
}
