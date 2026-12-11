package com.wenjunhuang.codeepiphany.services

import cats.effect.IO
import com.intellij.openapi.project.Project
import com.wenjunhuang.codeepiphany.model.CodeDojo
import com.wenjunhuang.codeepiphany.services.http.{ CookieStore, HttpClientManager }
import com.wenjunhuang.codeepiphany.utils.syntax.*
import com.wenjunhuang.codeepiphany.vfs.WebPreviewVirtualFile

final class IntelliJWebPreviewLauncher(project: Project) extends WebPreviewLauncher {
  override def open(preview: AuthenticatedWebPreview): IO[Unit] =
    IO.delay {
      val file = new WebPreviewVirtualFile(
        preview.url,
        preview.domain,
        preview.cookies,
        preview.title
      )
      WebPreviewVirtualFile.openEditor(file, project)
    }.evalOnEDTWithWrite()
}

object IntelliJWebPreviewOpener {
  def forProject(
    project: Project,
    cookieStore: CookieStore = HttpClientManager
  ): AuthenticatedWebPreviewOpener =
    new AuthenticatedWebPreviewOpener(cookieStore, new IntelliJWebPreviewLauncher(project))

  def openInEditor(
    project: Project,
    request: WebPreviewRequest,
    cookieStore: CookieStore = HttpClientManager
  ): IO[AuthenticatedWebPreview] =
    forProject(project, cookieStore).open(request)

  def openInEditorAndForget(
    project: Project,
    dojo: CodeDojo,
    url: String,
    title: String
  ): Unit =
    forProject(project)
      .open(dojo, url, title)
      .void
      .unsafeRunAndForget()
}
