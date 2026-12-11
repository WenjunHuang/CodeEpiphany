package com.wenjunhuang.codeepiphany.toolwindows.sidebar.submissionlog

import com.intellij.openapi.ui.{ SimpleToolWindowPanel, Splitter }
import com.intellij.ui.components.{ JBLabel, JBScrollPane }
import com.intellij.util.ui.components.BorderLayoutPanel
import com.wenjunhuang.codeepiphany.PluginBundle
import com.wenjunhuang.codeepiphany.services.submission.SubmissionDetail
import com.wenjunhuang.codeepiphany.toolwindows.sidebar.submissionlog.SubmissionView.EMPTY_FORM

import java.awt.Point
import javax.swing.{ JComponent, ScrollPaneConstants, SwingConstants }

class SubmissionView(
  submissionLogComponent: JComponent,
  resolveBrowserOpener: SubmissionDetail => Option[String => Unit] = _ => None,
  codeViewerFactory: SubmissionDetailView.CodeViewerFactory = SubmissionDetailView.createIntelliJCodeViewer
) extends SimpleToolWindowPanel(true, true) {
  private val myDetailView: SubmissionDetailView = new SubmissionDetailView(codeViewerFactory)
  private val myDetailScrollPane: JBScrollPane = new JBScrollPane(
    myDetailView.getComponent,
    ScrollPaneConstants.VERTICAL_SCROLLBAR_AS_NEEDED,
    ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER
  )
  private val mySplitter: Splitter = initSplitter()

  private def initSplitter(): Splitter = {
    val splitter = Splitter()
    splitter.setShowDividerControls(true)
    splitter.setFirstComponent(submissionLogComponent)
    splitter.setSecondComponent(EMPTY_FORM)

    setContent(splitter)
    splitter
  }

  def setDetailEmpty(): Unit =
    mySplitter.setSecondComponent(EMPTY_FORM)

  def setDetail(detail: SubmissionDetail): Unit = {
    myDetailView.render(detail, resolveBrowserOpener(detail))
    myDetailScrollPane.getViewport.setViewPosition(new Point(0, 0))
    if mySplitter.getSecondComponent ne myDetailScrollPane then mySplitter.setSecondComponent(myDetailScrollPane)
  }
}

object SubmissionView {
  val EMPTY_FORM: JComponent = BorderLayoutPanel().addToCenter(
    new JBLabel(PluginBundle.message("submission.view.empty"), SwingConstants.CENTER)
  )
}
