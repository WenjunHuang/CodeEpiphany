package com.wenjunhuang.codeepiphany.atcoder.services

import cats.effect.IO
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import com.wenjunhuang.codeepiphany.atcoder.models.AtCoderSubmissionResponse
import com.wenjunhuang.codeepiphany.atcoder.settings.AtCoderSettingsConfigurable
import com.wenjunhuang.codeepiphany.database.Tables.{ ATCODER_CHALLENGE, CHALLENGE, CHALLENGE_LANGUAGE }
import com.wenjunhuang.codeepiphany.model.{ CodeDojo, Language, LanguageVersion }
import com.wenjunhuang.codeepiphany.model.newtypes.SubmissionId
import com.wenjunhuang.codeepiphany.services.IntelliJWebPreviewOpener
import com.wenjunhuang.codeepiphany.services.submission.{
  BrowserVerificationRequest,
  IntelliJSubmissionPipeline,
  SubmissionAdapter,
  SubmissionUiPort,
  SubmissionUpdate
}
import com.wenjunhuang.codeepiphany.settings.ChallengeSettings.ChallengeSettingsStateItem
import fs2.Stream
import org.jooq.{ DSLContext, Record }
import org.typelevel.ci.CIString

import scala.jdk.OptionConverters.*

final case class AtCoderSubmissionRequest(
  contestId: String,
  problemId: String,
  language: Language,
  langVer: LanguageVersion,
  languageId: String
)

final class AtCoderSubmissionAdapter(api: AtCoderApi = AtCoderApi) extends SubmissionAdapter {
  override type Request  = AtCoderSubmissionRequest
  override type Response = AtCoderSubmissionResponse

  override val codeDojo: CodeDojo = CodeDojo.AtCoder

  override def prepareRequest(dsl: DSLContext, item: ChallengeSettingsStateItem): AtCoderSubmissionRequest =
    dsl
      .select(
        CHALLENGE.DOJOID,
        CHALLENGE_LANGUAGE.LANGUAGE,
        CHALLENGE_LANGUAGE.LANGUAGEVERSION,
        ATCODER_CHALLENGE.CONTESTID
      )
      .from(CHALLENGE)
      .innerJoin(ATCODER_CHALLENGE)
      .on(CHALLENGE.ID.eq(ATCODER_CHALLENGE.ID))
      .innerJoin(CHALLENGE_LANGUAGE)
      .on(CHALLENGE.ID.eq(CHALLENGE_LANGUAGE.CHALLENGEID))
      .where(CHALLENGE.ID.eq(item.challengeId).and(CHALLENGE_LANGUAGE.ID.eq(item.challengeLanguageId)))
      .fetchOptional()
      .toScala
      .flatMap(parseRecord)
      .getOrElse(throw new IllegalStateException("Cannot find challenge data"))

  override def submit(
    request: AtCoderSubmissionRequest,
    processedCode: String,
    ui: SubmissionUiPort
  ): Stream[IO, AtCoderSubmissionResponse] =
    api.submitAnswer(
      request.contestId,
      request.problemId,
      request.languageId,
      processedCode,
      ui.requestBrowserVerification(AtCoderSubmissionAdapter.turnstileVerificationRequest(request.contestId))
        .flatMap(AtCoderSubmissionAdapter.parseTurnstilePayload)
    )

  override def persistResponse(
    dsl: DSLContext,
    submissionId: SubmissionId,
    response: AtCoderSubmissionResponse
  ): SubmissionUpdate =
    SubmissionUpdate(response.result, response.message, response.submissionId)

  override def submissionDetailUrl(request: AtCoderSubmissionRequest, dojoSubmissionId: String): Option[String] =
    Option.when(dojoSubmissionId.nonEmpty)(AtCoderSubmissionAdapter.detailUrl(request.contestId, dojoSubmissionId))

  private def parseRecord(record: Record): Option[AtCoderSubmissionRequest] =
    for {
      contestId <- Option(record.get(ATCODER_CHALLENGE.CONTESTID))
      problemId <- Option(record.get(CHALLENGE.DOJOID))
      language  <- Language.fromCIString(CIString(record.get(CHALLENGE_LANGUAGE.LANGUAGE)))
      langVer = LanguageVersion.fromString(record.get(CHALLENGE_LANGUAGE.LANGUAGEVERSION))
      programTypeId <- AtCoderSettingsConfigurable.ATCODER_LANGUAGES.get((language, langVer))
    } yield AtCoderSubmissionRequest(contestId, problemId, language, langVer, programTypeId)
}

object AtCoderSubmissionAdapter {
  val TurnstileTitleKey     = "atcoder.cloudflare.turnstile"
  val TurnstileCancelledKey = "atcoder.cloudflare.cancelled"
  val TurnstileSiteKey      = "0x4AAAAAAA6HJUmmLP7mLxx0"

  def detailUrl(contestId: String, submissionId: String): String =
    s"https://${CodeDojo.AtCoder.domain.toString}/contests/$contestId/submissions/$submissionId/"

  def turnstileVerificationRequest(contestId: String): BrowserVerificationRequest =
    BrowserVerificationRequest.cloudflareTurnstile(
      dojo = CodeDojo.AtCoder,
      submitPageUrl = s"https://${CodeDojo.AtCoder.domain.toString}/contests/$contestId/submit",
      titleKey = TurnstileTitleKey,
      cancelledKey = TurnstileCancelledKey,
      containerSelector = "div.cf-challenge",
      siteKey = TurnstileSiteKey,
      extraPreludeJs = "",
      resultExprJs = """csrf + "," + turnstile""",
      logLabel = "CSRF and Turnstile result: "
    )

  def parseTurnstilePayload(payload: String): IO[(String, String)] =
    payload.split(",", -1) match {
      case Array(csrf, turnstile) if csrf.nonEmpty && turnstile.nonEmpty =>
        IO.pure((csrf, turnstile))
      case _ =>
        IO.raiseError(new IllegalArgumentException("Invalid CSRF and Turnstile response format"))
    }
}

class AtCoderSubmissionService(project: Project, api: AtCoderApi = AtCoderApi) {
  private val adapter = new AtCoderSubmissionAdapter(api)

  def submitCode(vf: VirtualFile): IO[Unit] =
    IntelliJSubmissionPipeline.submitVirtualFile(project, adapter, vf).void
}

object AtCoderSubmissionService {
  def showSubmissionDetails(project: Project, submissionId: String, contestId: String): Unit =
    IntelliJWebPreviewOpener.openInEditorAndForget(
      project,
      CodeDojo.AtCoder,
      AtCoderSubmissionAdapter.detailUrl(contestId, submissionId),
      submissionId
    )
}
