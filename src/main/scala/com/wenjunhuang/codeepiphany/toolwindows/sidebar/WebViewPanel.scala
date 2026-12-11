package com.wenjunhuang.codeepiphany.toolwindows.sidebar

import com.intellij.ide.CopyProvider
import com.intellij.openapi.Disposable
import com.intellij.openapi.actionSystem.*
import com.intellij.openapi.ui.SimpleToolWindowPanel
import com.intellij.openapi.util.Disposer
import com.intellij.ui.PopupHandler
import com.intellij.util.ui.{ JBInsets, JBUI }
import com.wenjunhuang.codeepiphany.actions.webview.WebviewActionProvider
import com.wenjunhuang.codeepiphany.services.webview.{
  ChallengeDescriptionDocument,
  IntelliJWebViewTheme,
  JcefWebViewTransport,
  LeetCodeArticleDocument,
  WebViewDocument,
  WebViewDocumentHost,
  WebViewPadding,
  WebViewRemoteRequestPolicy
}
import com.wenjunhuang.codeepiphany.utils.actions.{ DataSink, UiDataProvider }
import com.wenjunhuang.codeepiphany.utils.isDebug

import java.awt.event.{ MouseWheelEvent, MouseWheelListener }
import javax.swing.JComponent

/** Shared zoomable, copyable sidebar WebView panel shell hosting [[WebViewDocumentHost]]
  * across [[JcefWebViewTransport]].
  */
class WebViewPanel(
  parentDisposable: Disposable,
  onLinkClicked: String => Unit,
  initialDocument: WebViewDocument = WebViewDocument.ChallengeDescription(None),
  remoteRequestPolicy: WebViewRemoteRequestPolicy = WebViewRemoteRequestPolicy.PassThrough,
  rootResourcePath: String = WebViewDocumentHost.DefaultRootResourcePath,
  loadInitialDocument: Boolean = true
) extends SimpleToolWindowPanel(true)
    with CopyProvider
    with UiDataProvider
    with WebviewActionProvider
    with Disposable {

  private val actionManager = ActionManager.getInstance()
  private val actionGroup   = actionManager.getAction(SidebarActions.GROUP_TOOLBAR).asInstanceOf[ActionGroup]
  private val actionToolbar = actionManager.createActionToolbar(SidebarActions.ACTION_PLACE, actionGroup, true)
  actionToolbar.setTargetComponent(this)

  private val myTransport = new JcefWebViewTransport(rootResourcePath)
  private val myHost = new WebViewDocumentHost(
    transport = myTransport,
    themeSnapshotProvider = () => IntelliJWebViewTheme.snapshot(bodyPadding),
    onLinkClicked = onLinkClicked,
    remoteRequestPolicy = remoteRequestPolicy,
    initialDocument = initialDocument,
    rootResourcePath = rootResourcePath
  )

  myHost.start()

  private val MOUSE_WHEEL_LISTENER = new MouseWheelListener {
    override def mouseWheelMoved(e: MouseWheelEvent): Unit =
      if e.isControlDown then
        e.getWheelRotation match {
          case rotation if rotation < 0 => myHost.zoom = myHost.zoom * 1.2
          case rotation if rotation > 0 => myHost.zoom = myHost.zoom / 1.2
          case _                        => ()
        }
        e.consume()
  }

  setToolbar(actionToolbar.getComponent)
  setContent(myTransport.uiComponent)

  myTransport.preferredFocusedComponent.addMouseWheelListener(MOUSE_WHEEL_LISTENER)

  Disposer.register(parentDisposable, this)

  if !isDebug then
    PopupHandler.installPopupMenu(
      myTransport.preferredFocusedComponent,
      SidebarActions.GROUP_POPUP,
      SidebarActions.ACTION_PLACE
    )

  if loadInitialDocument then myHost.reload()

  def setDocument(document: WebViewDocument): Unit =
    myHost.setDocument(document)

  def setChallengeDescription(document: Option[ChallengeDescriptionDocument]): Unit =
    myHost.setChallengeDescription(document)

  def setLeetCodeArticle(document: Option[LeetCodeArticleDocument]): Unit =
    myHost.setLeetCodeArticle(document)

  override def uiDataSnapshot(dataSink: DataSink): Unit = {
    dataSink.set(WebviewActionProvider.DATA_KEY, this)
    dataSink.set(PlatformDataKeys.COPY_PROVIDER, this)
  }

  override def dispose(): Unit = {
    myTransport.preferredFocusedComponent.removeMouseWheelListener(MOUSE_WHEEL_LISTENER)
    myHost.dispose()
    Disposer.dispose(myTransport)
  }

  override def zoomIn(): Unit     = myHost.zoomIn()
  override def zoomOut(): Unit    = myHost.zoomOut()
  override def canZoomIn: Boolean = myHost.canZoomIn
  override def canZoomOut: Boolean = myHost.canZoomOut
  override def actualZoom(): Unit = myHost.actualZoom()
  override def zoom: Double       = myHost.zoom

  override def performCopy(dataContext: DataContext): Unit =
    myHost.performCopy()

  override def isCopyEnabled(dataContext: DataContext): Boolean = true

  override def isCopyVisible(dataContext: DataContext): Boolean = true

  override def getActionUpdateThread: ActionUpdateThread = ActionUpdateThread.EDT

  private def bodyPadding: Option[WebViewPadding] = {
    // Align the HTML body to the left with the toolbar's first action and
    // ensure it has the same vertical padding as the toolbar for a visually pleasing layout.
    val toolbarComp = actionToolbar.getComponent
    val firstChildInsets =
      if toolbarComp.getComponentCount > 0 then
        toolbarComp.getComponent(0) match {
          case child: JComponent => JBInsets.create(child.getInsets())
          case _                 => JBUI.emptyInsets()
        }
      else JBUI.emptyInsets()
    val insets = JBInsets.addInsets(
      Option(toolbarComp.getInsets())
        .map(JBInsets.create)
        .getOrElse(JBUI.emptyInsets()),
      firstChildInsets
    )
    Some(WebViewPadding(insets.top, insets.right, insets.bottom, insets.left))
  }
}
