package com.wenjunhuang.codeepiphany.services.submission

import cats.effect.IO
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogBuilder
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.ui.DocumentAdapter
import com.intellij.ui.components.{ JBLabel, JBTextField }
import com.intellij.util.IconUtil
import com.intellij.util.ui.JBImageIcon
import com.intellij.util.ui.components.BorderLayoutPanel
import com.wenjunhuang.codeepiphany.PluginBundle
import com.wenjunhuang.codeepiphany.services.{
  AuthenticatedWebPreviewOpener,
  ChallengeRepository,
  IntelliJWebPreviewOpener,
  WebPreviewRequest,
  console
}
import com.wenjunhuang.codeepiphany.services.console.MessageSeg
import com.wenjunhuang.codeepiphany.services.http.{ CookieStore, HttpClientManager }
import com.wenjunhuang.codeepiphany.utils.syntax.*

import java.util.concurrent.CancellationException
import javax.imageio.ImageIO
import javax.swing.event.DocumentEvent

final class IntelliJSubmissionUiPort(
  project: Project,
  cookieStore: CookieStore = HttpClientManager,
  previewOpener: AuthenticatedWebPreviewOpener
) extends SubmissionUiPort {

  override def reportSubmissionResult(message: SubmissionConsoleMessage): IO[Unit] = {
    val segments: List[MessageSeg] = (message.detailLinkLabel, message.detailPreview) match {
      case (Some(label), Some(previewRequest)) =>
        List(
          MessageSeg.Hyperlink(
            label,
            _ => openWebPreview(previewRequest).unsafeRunAndForget()
          ),
          MessageSeg.Str("\n"),
          MessageSeg.Str(message.text)
        )
      case _ =>
        List(MessageSeg.Str(message.text))
    }

    message.level match {
      case ConsoleReportLevel.Info =>
        console.info(project, message.dojo, segments*)
      case ConsoleReportLevel.Error =>
        console.error(project, message.dojo, segments*)
    }
  }

  override def openWebPreview(request: WebPreviewRequest): IO[Unit] =
    previewOpener.open(request).void

  override def requestBrowserVerification(request: BrowserVerificationRequest): IO[String] =
    BrowserVerificationDialog.show(project, request, cookieStore)

  override def requestImageCaptcha(request: ImageCaptchaRequest): IO[String] =
    IO.delay {
      val captchaImage = Option(ImageIO.read(request.imageBytes.toInputStream))
        .getOrElse(throw new IllegalArgumentException("Failed to decode captcha image"))
      val input = JBTextField(6)
      val dialog = DialogBuilder(project)
        .centerPanel(
          BorderLayoutPanel(0, 5)
            .addToCenter(JBLabel(IconUtil.scale(JBImageIcon(captchaImage), null, 2.0)))
            .addToBottom(input)
        )
      dialog.setTitle(PluginBundle.message(request.titleKey))
      dialog.addOkAction()
      dialog.addCancelAction()
      dialog.okActionEnabled(false)
      input.getDocument.addDocumentListener(new DocumentAdapter {
        override def textChanged(e: DocumentEvent): Unit =
          dialog.okActionEnabled(e.getDocument.getLength > 0)
      })

      if !dialog.showAndGet() then
        throw new CancellationException(PluginBundle.message(request.cancelledKey))
      else input.getText
    }.evalOnEDTDefault()
}

object IntelliJSubmissionPipeline {
  def forProject(
    project: Project,
    cookieStore: CookieStore = HttpClientManager
  ): SubmissionPipeline = {
    val previewOpener = IntelliJWebPreviewOpener.forProject(project, cookieStore)
    val uiPort        = new IntelliJSubmissionUiPort(project, cookieStore, previewOpener)
    new SubmissionPipeline(
      dslContextResource = ChallengeRepository.getInstance(project).getDSLContextResource,
      uiPort = uiPort
    )
  }

  def submitVirtualFile(
    project: Project,
    adapter: SubmissionAdapter,
    vf: VirtualFile,
    cookieStore: CookieStore = HttpClientManager
  ): IO[SubmissionExecutionResult] =
    SubmissionCodeLoader.findSettingItem(project, adapter.codeDojo, vf).flatMap { item =>
      forProject(project, cookieStore).submit(
        adapter = adapter,
        item = item,
        readLocalCode = SubmissionCodeLoader.readVirtualFile(vf)
      )
    }
}
