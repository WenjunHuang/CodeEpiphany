package com.wenjunhuang.codeepiphany.luogu.services

import cats.effect.IO
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import com.wenjunhuang.codeepiphany.database.Tables.{ CHALLENGE, CHALLENGE_LANGUAGE }
import com.wenjunhuang.codeepiphany.luogu.models.LuoGuSubmissionResponse
import com.wenjunhuang.codeepiphany.luogu.settings.LuoGuSettingsConfigurable
import com.wenjunhuang.codeepiphany.model.{ CodeDojo, Language, LanguageVersion }
import com.wenjunhuang.codeepiphany.model.newtypes.SubmissionId
import com.wenjunhuang.codeepiphany.services.IntelliJWebPreviewOpener
import com.wenjunhuang.codeepiphany.services.submission.{
  BrowserVerificationRequest,
  ImageCaptchaRequest,
  IntelliJSubmissionPipeline,
  SubmissionAdapter,
  SubmissionUiPort,
  SubmissionUpdate,
  VerificationPageSource
}
import com.wenjunhuang.codeepiphany.settings.ChallengeSettings.ChallengeSettingsStateItem
import fs2.Stream
import io.circe.Json
import org.jooq.{ DSLContext, Record }
import org.typelevel.ci.CIString
import scodec.bits.ByteVector

import scala.jdk.OptionConverters.*

final case class LuoGuSubmissionRequest(
  problemId: String,
  language: Language,
  langVer: LanguageVersion,
  languageId: String
)

final class LuoGuSubmissionAdapter(api: LuoGuApi = LuoGuApi) extends SubmissionAdapter {
  override type Request  = LuoGuSubmissionRequest
  override type Response = LuoGuSubmissionResponse

  override val codeDojo: CodeDojo = CodeDojo.LuoGu

  override def prepareRequest(dsl: DSLContext, item: ChallengeSettingsStateItem): LuoGuSubmissionRequest =
    dsl
      .select(CHALLENGE.DOJOID, CHALLENGE_LANGUAGE.LANGUAGE, CHALLENGE_LANGUAGE.LANGUAGEVERSION)
      .from(CHALLENGE)
      .innerJoin(CHALLENGE_LANGUAGE)
      .on(CHALLENGE.ID.eq(CHALLENGE_LANGUAGE.CHALLENGEID))
      .where(CHALLENGE.ID.eq(item.challengeId).and(CHALLENGE_LANGUAGE.ID.eq(item.challengeLanguageId)))
      .fetchOptional()
      .toScala
      .flatMap(parseRecord)
      .getOrElse(throw new IllegalStateException("Cannot find challenge data"))

  override def submit(
    request: LuoGuSubmissionRequest,
    processedCode: String,
    ui: SubmissionUiPort
  ): Stream[IO, LuoGuSubmissionResponse] =
    api.submitAnswer(
      request.problemId,
      request.languageId,
      processedCode,
      {
        case AnswerCaptcha.YiDun(code, state) =>
          ui.requestBrowserVerification(LuoGuSubmissionAdapter.yiDunVerificationRequest(code, state))
        case AnswerCaptcha.Image(captchaBytes) =>
          ui.requestImageCaptcha(LuoGuSubmissionAdapter.imageCaptchaRequest(captchaBytes))
      }
    )

  override def persistResponse(
    dsl: DSLContext,
    submissionId: SubmissionId,
    response: LuoGuSubmissionResponse
  ): SubmissionUpdate =
    SubmissionUpdate(response.result, response.message, response.submissionId)

  override def submissionDetailUrl(request: LuoGuSubmissionRequest, dojoSubmissionId: String): Option[String] =
    Option.when(dojoSubmissionId.nonEmpty)(LuoGuSubmissionAdapter.detailUrl(dojoSubmissionId))

  private def parseRecord(record: Record): Option[LuoGuSubmissionRequest] =
    for {
      problemId <- Option(record.get(CHALLENGE.DOJOID))
      language  <- Language.fromCIString(CIString(record.get(CHALLENGE_LANGUAGE.LANGUAGE)))
      langVer = LanguageVersion.fromString(record.get(CHALLENGE_LANGUAGE.LANGUAGEVERSION))
      programTypeId <- LuoGuSettingsConfigurable.LUOGU_LANGUAGES.get((language, langVer))
    } yield LuoGuSubmissionRequest(problemId, language, langVer, programTypeId)
}

object LuoGuSubmissionAdapter {
  val CaptchaTitleKey     = "luogu.captcha.dialogTitle"
  val CaptchaCancelledKey = "luogu.captcha.cancelled"
  val YiDunResourceRoot   = "webview"
  val YiDunEntryPath      = "luoguYiDun/index.html"

  def detailUrl(submissionId: String): String =
    s"https://${CodeDojo.LuoGu.domain.toString}/record/$submissionId"

  def yiDunVerificationRequest(code: String, state: String): BrowserVerificationRequest =
    BrowserVerificationRequest(
      dojo = CodeDojo.LuoGu,
      pageSource = VerificationPageSource.LocalResource(YiDunResourceRoot, YiDunEntryPath),
      titleKey = CaptchaTitleKey,
      cancelledKey = CaptchaCancelledKey,
      hideUntilLoaded = false,
      buildInjectionScript = (_, injectCallback) => {
        val escapedCode  = Json.fromString(code).noSpaces
        val escapedState = Json.fromString(state).noSpaces
        s"""window.showYiDunCaptcha($escapedCode, $escapedState, function(result){${injectCallback("result")}});"""
      }
    )

  def imageCaptchaRequest(captchaBytes: ByteVector): ImageCaptchaRequest =
    ImageCaptchaRequest(
      dojo = CodeDojo.LuoGu,
      imageBytes = captchaBytes,
      titleKey = CaptchaTitleKey,
      cancelledKey = CaptchaCancelledKey
    )
}

class LuoGuSubmissionService(project: Project, api: LuoGuApi = LuoGuApi) {
  private val adapter = new LuoGuSubmissionAdapter(api)

  def submitCode(vf: VirtualFile): IO[Unit] =
    IntelliJSubmissionPipeline.submitVirtualFile(project, adapter, vf).void
}

object LuoGuSubmissionService {
  def showSubmissionDetails(project: Project, submissionId: String): Unit =
    IntelliJWebPreviewOpener.openInEditorAndForget(
      project,
      CodeDojo.LuoGu,
      LuoGuSubmissionAdapter.detailUrl(submissionId),
      submissionId
    )
}
