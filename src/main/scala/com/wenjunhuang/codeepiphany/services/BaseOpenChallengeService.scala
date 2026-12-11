package com.wenjunhuang.codeepiphany.services

import cats.data.ReaderT
import cats.effect.IO
import cats.syntax.all.*
import com.intellij.openapi.options.ShowSettingsUtil
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.MessageDialogBuilder
import com.intellij.openapi.util.text.StringUtil
import com.intellij.openapi.vfs.VirtualFile
import com.wenjunhuang.codeepiphany.database.Tables.*
import com.wenjunhuang.codeepiphany.database.tables.records.{ ChallengeLanguageRecord, ChallengeRecord }
import com.wenjunhuang.codeepiphany.model.newtypes.*
import com.wenjunhuang.codeepiphany.model.{ CodeDojo, Language, LanguageVersion }
import com.wenjunhuang.codeepiphany.services.BaseOpenChallengeService.TestCasesHolder
import com.wenjunhuang.codeepiphany.services.database.getOrCreateDefaultSolution
import com.wenjunhuang.codeepiphany.services.file.{
  openTextEditor,
  refreshAndFindFileByIoFile,
  saveTextWithConflictResolution
}
import com.wenjunhuang.codeepiphany.services.template.{ ChallengeTemplateRenderer, RenderedChallenge }
import com.wenjunhuang.codeepiphany.settings.ChallengeSettings
import com.wenjunhuang.codeepiphany.settings.ChallengeSettings.{ ChallengeSettingsStateItem, TestCase }
import com.wenjunhuang.codeepiphany.settings.dojo.BaseCodeDojoSettings.LanguageSettingsState
import com.wenjunhuang.codeepiphany.settings.dojo.BaseSettingsConfigurable
import com.wenjunhuang.codeepiphany.utils.IdGenerator
import com.wenjunhuang.codeepiphany.utils.syntax.*
import org.jooq.DSLContext

import java.io.File
import java.nio.file.{ Files, InvalidPathException, Path }
import scala.jdk.OptionConverters.*

abstract class BaseOpenChallengeService[Req, Template: TestCasesHolder](
  protected val myProject: Project,
  protected val myCodeDojo: CodeDojo,
  protected val myConfigClass: Class[? <: BaseSettingsConfigurable]
) {

  case class ServiceState(
    sourceFolder: File,
    language: Language,
    languageVersion: LanguageVersion,
    fileNameTemplate: FileNameTemplate,
    codeTemplate: CodeTemplate,
    req: Req,
    template: Template,
    codeDojoChallengeId: CodeDojoChallengeId
  )

  protected def findLanguageSetting(language: Language, languageVersion: LanguageVersion): Option[LanguageSettingsState]
  protected def fillChallengeRecord(record: ChallengeRecord, state: ServiceState): Unit
  protected def storeExtraChallengeData(
    dsl: DSLContext,
    challenge: Template,
    challengeRecord: ChallengeRecord,
    challengeLanguageRecord: ChallengeLanguageRecord
  ): Unit

  protected def createTemplate(
    req: Req,
    language: Language,
    languageVersion: LanguageVersion
  ): IO[(CodeDojoChallengeId, Template)]

  def openChallenge(req: Req, language: Language, languageVersion: LanguageVersion): IO[Unit] = {
    for {
      settingsResult <- prepareState(req, language, languageVersion)
      _              <- processChallenge().run(settingsResult)
    } yield ()
  }

  protected def templateRenderer: ChallengeTemplateRenderer = ChallengeTemplateRenderer.defaultRenderer()

  private def processChallenge(): ReaderT[IO, ServiceState, Unit] = {
    for {
      state    <- ReaderT.ask[IO, ServiceState]
      rendered <- generateFileContent()
      codeFile <- createNewChallenge(rendered.filePath.resolveIn(state.sourceFolder), rendered.code)
      _        <- ReaderT.liftF(openTextEditor(codeFile, myProject))
    } yield ()
  }

  private def generateFileContent(): ReaderT[IO, ServiceState, RenderedChallenge] = {
    for {
      state <- ReaderT.ask[IO, ServiceState]
      result <- ReaderT.liftF(
        templateRenderer
          .renderChallenge(
            fileNameTemplate = state.fileNameTemplate.value,
            codeTemplate = state.codeTemplate.value,
            language = state.language,
            challenge = state.template
          )
          .liftTo[IO]
      )
    } yield result
  }

  private def createNewChallenge(file: File, code: String): ReaderT[IO, ServiceState, VirtualFile] = {
    for {
      vf <- ReaderT.liftF(
        saveTextWithConflictResolution(file, code)
          .flatMap(_.liftTo[IO](new Exception("Failed to save file")))
          .flatMap(refreshAndFindFileByIoFile)
      )
      (challengeId, langId, solutionId) <- storeChallengeToDatabase(code)
      _                                 <- updateChallengeSettings(vf, challengeId, langId, solutionId)
    } yield vf
  }

  private def updateChallengeSettings(
    vf: VirtualFile,
    challengeId: ChallengeId,
    challengeLanguageId: ChallengeLanguageId,
    solutionId: SolutionId
  ): ReaderT[IO, ServiceState, VirtualFile] =
    for {
      state <- ReaderT.ask[IO, ServiceState]
      vf <- ReaderT.liftF(IO.delay {
        ChallengeSettings
          .getInstance(myProject)
          .addChallenge(
            vf,
            ChallengeSettingsStateItem(
              challengeId,
              challengeLanguageId,
              myCodeDojo,
              state.language,
              solutionId,
              summon[TestCasesHolder[Template]].getTestCases(state.template),
              summon[TestCasesHolder[Template]].getTestCases(state.template)
            )
          )
        vf
      })
    } yield vf

  private def storeChallengeToDatabase(
    code: String
  ): ReaderT[IO, ServiceState, (ChallengeId, ChallengeLanguageId, SolutionId)] = {
    for {
      state <- ReaderT.ask[IO, ServiceState]
      result <- ReaderT.liftF(ChallengeRepository.getInstance(myProject).getDSLContextResource.use { client =>
        IO.blocking {
          client.transactionResult { trx =>
            val dsl = trx.dsl()
            val challengeRecord = dsl.fetchOne(
              CHALLENGE,
              CHALLENGE.DOJO.eq(myCodeDojo.value).and(CHALLENGE.DOJOID.eq(state.codeDojoChallengeId.value))
            ) match {
              case null => dsl.newRecord(CHALLENGE).setId(IdGenerator.nextId())
              case r    => r
            }
            fillChallengeRecord(challengeRecord, state)
            challengeRecord.store()

            val challengeLanguageRecord = dsl
              .fetchOptional(
                CHALLENGE_LANGUAGE,
                CHALLENGE_LANGUAGE.CHALLENGEID
                  .eq(challengeRecord.getId)
                  .and(CHALLENGE_LANGUAGE.LANGUAGE.eq(state.language.value))
                  .and(CHALLENGE_LANGUAGE.LANGUAGEVERSION.eq(state.languageVersion.version))
              )
              .toScala match
              case None =>
                dsl
                  .newRecord(CHALLENGE_LANGUAGE)
                  .setId(IdGenerator.nextId())
              case Some(r) => r
            challengeLanguageRecord.setChallengeid(challengeRecord.getId)
            challengeLanguageRecord.setLanguage(state.language.value)
            challengeLanguageRecord.setLanguageversion(state.languageVersion.version)
            challengeLanguageRecord.setCodetemplate(StringUtil.convertLineSeparators(code))
            challengeLanguageRecord.store()

            storeExtraChallengeData(dsl, state.template, challengeRecord, challengeLanguageRecord)

            val defaultSolutionId = getOrCreateDefaultSolution(dsl, challengeRecord.getId)

            (
              ChallengeId(challengeRecord.getId),
              ChallengeLanguageId(challengeLanguageRecord.getId),
              SolutionId(defaultSolutionId)
            )
          }
        }
      })
    } yield result
  }

  private def prepareState(req: Req, language: Language, languageVersion: LanguageVersion): IO[ServiceState] = {
    for {
      setting <- IO.delay {
        findLanguageSetting(language, languageVersion) match
          case Some(state) if BaseOpenChallengeService.isSettingsValid(state, language, languageVersion) =>
            state
          case _ =>
            handleInvalidSettings()
            throw new Exception("Settings are invalid")
      }.evalOnEDTAny()
      (codeDojoChallengeId, template) <- createTemplate(req, language, languageVersion)
    } yield {
      ServiceState(
        File(setting.sourceFolder.get),
        language,
        languageVersion,
        FileNameTemplate(setting.fileNameTemplate.get),
        CodeTemplate(setting.codeTemplate.get),
        req,
        template,
        codeDojoChallengeId
      )
    }
  }

  private def handleInvalidSettings(): Unit = {
    val result = MessageDialogBuilder
      .yesNo("Error", "Please configure source folder and language settings")
      .ask(myProject)
    if (result) {
      ShowSettingsUtil.getInstance().showSettingsDialog(myProject, myConfigClass)
    }
  }
}

object BaseOpenChallengeService {
  trait TestCasesHolder[F] {
    def getTestCases(template: F): List[TestCase]
  }

  /** Pure, side-effect-free validation of persisted language settings (never creates directories on disk). */
  def isSettingsValid(
    state: LanguageSettingsState,
    language: Language,
    languageVersion: LanguageVersion
  ): Boolean = {
    state.sourceFolder.exists(isValidSourceFolder) &&
    state.language.contains(language) &&
    state.languageVersion.contains(languageVersion) &&
    state.fileNameTemplate.exists(_.trim.nonEmpty) &&
    state.codeTemplate.exists(_.trim.nonEmpty)
  }

  def isValidSourceFolder(pathStr: String): Boolean = {
    if pathStr == null || pathStr.trim.isEmpty then false
    else
      try {
        var current = Path.of(pathStr).toAbsolutePath.normalize()
        while current != null && !Files.exists(current) do current = current.getParent
        current != null && Files.isDirectory(current)
      } catch {
        case _: InvalidPathException => false
      }
  }
}
