package com.wenjunhuang.codeepiphany.editor.actions

import com.intellij.openapi.actionSystem.*
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Key
import com.intellij.openapi.vfs.VirtualFile
import com.wenjunhuang.codeepiphany.PluginBundle
import com.wenjunhuang.codeepiphany.editor.actions.RunTestAction.RunTestProvider
import com.wenjunhuang.codeepiphany.editor.extensions.ChallengeEditorProvider
import com.wenjunhuang.codeepiphany.editor.services.runCode
import com.wenjunhuang.codeepiphany.model.{ CodeDojo, Language }
import com.wenjunhuang.codeepiphany.services.AuthService
import com.wenjunhuang.codeepiphany.services.file.saveEditedFile
import com.wenjunhuang.codeepiphany.services.runner.IntelliJAcmRunConfigLauncher
import com.wenjunhuang.codeepiphany.utils.actions.{ ActionCompatible, FileEditorKeyNotNull, ProjectNonNull }
import com.wenjunhuang.codeepiphany.utils.extensions.*

class RunTestAction
    extends AnAction
    with ActionCompatible
    with ProjectNonNull
    with FileEditorKeyNotNull[RunTestProvider](RunTestAction.RUNTEST_PROVIDER_KEY) {
  override def actionPerformed(e: AnActionEvent): Unit = {
    getValue(e).runCurrent()
  }

  override def update(event: AnActionEvent): Unit = {
    val available =
      isSatisfied(event) && {
        val provider = getValue(event)
        provider.isAvailable && (!provider.requiresLogin || isEditorUserLoggedIn(event))
      }
    event.getPresentation.setEnabledAndVisible(available)
  }

  private def isEditorUserLoggedIn(event: AnActionEvent): Boolean = {
    getEditor(event).getUserData(ChallengeEditorProvider.FILEEDITOR_CODEDOJO_KEY) match {
      case null               => false
      case codeDojo: CodeDojo => AuthService.getInstance(event.getProject).isLoggedIn(codeDojo)
    }
  }
}

object RunTestAction {
  val RUNTEST_PROVIDER_KEY: Key[RunTestProvider] = Key[RunTestProvider]("RunTestProvider")

  trait RunTestProvider {
    def runCurrent(): Unit
    def isAvailable: Boolean   = true
    def requiresLogin: Boolean = true
  }

  object RunTestProvider {

    def createProvider(vf: VirtualFile, project: Project, codeDojo: CodeDojo): RunTestProvider =
      new RunTestProvider {
        override def runCurrent(): Unit = {
          (saveEditedFile(vf) *>
            runCode(vf, codeDojo, project))
            .unsafeRunAsBackgroundProgressCancellable(project, PluginBundle.message("background.runningTest"))
        }
      }

    def createAcmLocalProvider(
      vf: VirtualFile,
      project: Project,
      codeDojo: CodeDojo,
      language: Language
    ): RunTestProvider =
      new RunTestProvider {
        private val runner = IntelliJAcmRunConfigLauncher.runnerFor(project)

        override def isAvailable: Boolean = runner.isAvailable(codeDojo, language)

        override def requiresLogin: Boolean = false

        override def runCurrent(): Unit = {
          (saveEditedFile(vf) *>
            runCode(vf, codeDojo, project))
            .unsafeRunAsBackgroundProgressCancellable(project, PluginBundle.message("background.runningTest"))
        }
      }
  }
}
