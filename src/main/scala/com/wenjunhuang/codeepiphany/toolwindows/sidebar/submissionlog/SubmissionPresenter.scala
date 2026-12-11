package com.wenjunhuang.codeepiphany.toolwindows.sidebar.submissionlog

import cats.effect.IO
import cats.effect.std.Queue
import com.intellij.openapi.Disposable
import com.intellij.openapi.project.Project
import com.wenjunhuang.codeepiphany.model.newtypes.SubmissionId
import com.wenjunhuang.codeepiphany.services.submission.{ SubmissionDetail, SubmissionHistoryQuery }
import com.wenjunhuang.codeepiphany.utils.syntax.*
import org.typelevel.log4cats.LoggerFactory

import javax.swing.JComponent

class SubmissionPresenter(
  private val myProject: Project,
  private val myQuery: SubmissionHistoryQuery,
  private val myResolveBrowserOpener: SubmissionDetail => Option[String => Unit] = _ => None
) extends Disposable {
  private val mySubmissionLogPresenter = new SubmissionLogPresenter(myProject, myQuery)
  private val myView = SubmissionView(
    submissionLogComponent = mySubmissionLogPresenter.getViewComponent,
    resolveBrowserOpener = myResolveBrowserOpener
  )
  private val myLogger                 = LoggerFactory.getLogger[IO]

  @volatile
  private var mySelectedSubmissionQueue: Option[Queue[IO, Option[Option[SubmissionId]]]] = None

  private val mySelectedSubmissionCanceller =
    myQuery
      .detailSelectionStream(
        onDetail = {
          case Some(detail) =>
            IO.delay {
              myView.setDetail(detail)
            }.evalOnEDTAny()
          case None =>
            IO.delay {
              myView.setDetailEmpty()
            }.evalOnEDTAny()
        },
        onError = e => myLogger.warn(e)("Failed to load submission detail")
      )
      .evalMap { queue =>
        IO.delay { mySelectedSubmissionQueue = Some(queue) }
      }
      .onFinalize(IO.delay { mySelectedSubmissionQueue = None })
      .useForever
      .unsafeRunCancelable()

  mySubmissionLogPresenter.getQueryResultTableSelectionModel.addListSelectionListener { e =>
    if !e.getValueIsAdjusting then
      val selectedIndex = mySubmissionLogPresenter.getQueryResultTableSelectionModel.getMinSelectionIndex
      val selection =
        if selectedIndex >= 0 && selectedIndex < mySubmissionLogPresenter.getQueryResultTableModel.getRowCount then
          Some(mySubmissionLogPresenter.getQueryResultTableModel.getItem(selectedIndex).id)
        else None
      mySelectedSubmissionQueue.foreach(_.offer(Some(selection)).unsafeRunAndForget())
  }

  def getView: JComponent = myView.getComponent

  override def dispose(): Unit = {
    mySelectedSubmissionQueue.foreach(_.offer(None).unsafeRunAndForget())
    mySelectedSubmissionCanceller()
  }
}
