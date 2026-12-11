package com.wenjunhuang.codeepiphany.editor

import cats.effect.IO
import cats.syntax.all.*
import com.intellij.openapi.application.{ ApplicationManager, ModalityState }
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.{ VfsUtilCore, VirtualFile }
import com.wenjunhuang.codeepiphany.PluginBundle
import com.wenjunhuang.codeepiphany.atcoder.services.AtCoderSubmissionService
import com.wenjunhuang.codeepiphany.codeforces.services.CodeForcesSubmissionService
import com.wenjunhuang.codeepiphany.hackerrank.services.{ HackerRankEvaluationService, HackerRankSubmissionService }
import com.wenjunhuang.codeepiphany.leetcode.services.{ LeetCodeEvaluationService, LeetCodeSubmissionService }
import com.wenjunhuang.codeepiphany.luogu.services.LuoGuSubmissionService
import com.wenjunhuang.codeepiphany.model.{ CodeDojo, Language }
import com.wenjunhuang.codeepiphany.services.console
import com.wenjunhuang.codeepiphany.services.console.showConsole
import com.wenjunhuang.codeepiphany.services.runner.{
  AcmLocalRunOutcome,
  AcmLocalRunRequest,
  AcmLocalTestRunner,
  IntelliJAcmRunConfigLauncher
}
import com.wenjunhuang.codeepiphany.settings.ChallengeSettings
import com.wenjunhuang.codeepiphany.utils.extensions.*
import com.wenjunhuang.codeepiphany.utils.syntax.*
import org.typelevel.log4cats.LoggerFactory

import scala.jdk.CollectionConverters.*

object services {
  def runCode(vf: VirtualFile, codeDojo: CodeDojo, project: Project): IO[Unit] = {
    showConsole(project)
      *> console.info(project, codeDojo, PluginBundle.message("test.code.start", vf.getName))
      *> IO.delay {
        val settings = ChallengeSettings.getInstance(project)
        settings.findChallengeId(vf)
      }.flatMap {
        case Some(item) =>
          item.dojo match
            case CodeDojo.HackerRank =>
              HackerRankEvaluationService(project).evaluateCode(vf, item.testCases.asScala.toList.some)
            case CodeDojo.LeetCodeCN =>
              ChallengeSettings
                .getInstance(project)
                .findChallengeId(vf) match {
                case Some(challenge) =>
                  LeetCodeEvaluationService(project, CodeDojo.LeetCodeCN).evaluateCode(
                    vf,
                    challenge.testCases.asScala.toList.some
                  )
                case None =>
                  IO.raiseError(new IllegalStateException(PluginBundle.message("error.no.challenge", vf.getName)))
              }

            case CodeDojo.LeetCode =>
              LeetCodeEvaluationService(project, CodeDojo.LeetCode).evaluateCode(vf, item.testCases.asScala.toList.some)
            case CodeDojo.CodeForces | CodeDojo.AtCoder | CodeDojo.LuoGu =>
              val input = AcmLocalTestRunner.selectActiveTestCaseInput(
                item.testCases.asScala.toList,
                item.defaultTestCases.asScala.toList
              )
              runAcmLocalTestCase(vf, project, item.dojo, item.language, input).flatMap {
                case AcmLocalRunOutcome.Executed(_) => IO.unit
                case AcmLocalRunOutcome.UnsupportedDojoOrLanguage(_, lang) =>
                  console.warn(project, item.dojo, PluginBundle.message("error.notSupportLanguage", lang.show, ""))
                case AcmLocalRunOutcome.MissingIdePlugin(lang, configTypeId) =>
                  console.warn(
                    project,
                    item.dojo,
                    s"Local runner plugin ($configTypeId) is not installed for ${lang.show}."
                  )
              }
        case None => IO.unit
      }.handleErrorWith { e =>
        console.error(project, PluginBundle.message("test.code.error", e.getMessage))
      }
  }

  def runAcmLocalTestCase(
    vf: VirtualFile,
    project: Project,
    codeDojo: CodeDojo,
    language: Language,
    input: String,
    modalityState: ModalityState = ModalityState.defaultModalityState()
  ): IO[AcmLocalRunOutcome] = {
    val runner = IntelliJAcmRunConfigLauncher.runnerFor(project, () => modalityState)
    for {
      sourceCode <-
        if language == Language.Java then IO.blocking(VfsUtilCore.loadText(vf)).map(Some(_))
        else IO.pure(None)
      request = AcmLocalRunRequest(
        codeDojo = codeDojo,
        language = language,
        runConfigurationTitle = vf.getNameWithoutExtension,
        sourceFilePath = vf.getPath,
        stdinContent = input,
        sourceCode = sourceCode
      )
      outcome <- runner.run(request)
    } yield outcome
  }

  def runAcmLocalTestCaseFromDialog(
    vf: VirtualFile,
    project: Project,
    codeDojo: CodeDojo,
    language: Language,
    input: String
  ): Unit = {
    val modalityState = ModalityState.current()
    val fdm           = FileDocumentManager.getInstance()
    if fdm.isFileModified(vf) then
      Option(fdm.getDocument(vf)).foreach { doc =>
        ApplicationManager.getApplication.runWriteAction(new Runnable {
          override def run(): Unit = fdm.saveDocument(doc)
        })
      }

    runAcmLocalTestCase(vf, project, codeDojo, language, input, modalityState)
      .void
      .handleErrorWith { e =>
        console.error(project, codeDojo, PluginBundle.message("test.code.error", e.getMessage))
      }
      .unsafeRunAsBackgroundProgressCancellable(project, PluginBundle.message("background.runningTest"))
  }

  def submitCode(vf: VirtualFile, codeDojo: CodeDojo, project: Project): IO[Unit] = {
    val logger   = LoggerFactory.getLogger[IO]
    val settings = ChallengeSettings.getInstance(project)
    (settings.findChallengeId(vf) match
      case Some(item) =>
        showConsole(project) *> console.info(
          project,
          codeDojo,
          PluginBundle.message("submit.code.start", vf.getName, item.dojo.show)
        ) >>
          (
            item.dojo match
              case CodeDojo.HackerRank => HackerRankSubmissionService(project).submitCode(vf)
              case CodeDojo.LeetCodeCN => LeetCodeSubmissionService(project, CodeDojo.LeetCodeCN).submitCode(vf)
              case CodeDojo.LeetCode   => LeetCodeSubmissionService(project, CodeDojo.LeetCode).submitCode(vf)
              case CodeDojo.CodeForces => CodeForcesSubmissionService(project).submitCode(vf)
              case CodeDojo.AtCoder    => AtCoderSubmissionService(project).submitCode(vf)
              case CodeDojo.LuoGu      => LuoGuSubmissionService(project).submitCode(vf)
          )
      case None => IO.unit
    ).handleErrorWith { e =>
      console.error(project, PluginBundle.message("error.submit.code", e.getMessage)) >>
        logger.warn(e)("Error to submit code")
    }
  }
}
