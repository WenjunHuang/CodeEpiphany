package com.wenjunhuang.codeepiphany.codeforces.services

import cats.effect.IO
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import com.wenjunhuang.codeepiphany.codeforces.models.CodeForcesSubmissionResponse
import com.wenjunhuang.codeepiphany.codeforces.settings.CodeForcesSettingsConfigurable
import com.wenjunhuang.codeepiphany.database.Tables.{ CHALLENGE, CHALLENGE_LANGUAGE, CODEFORCES_CHALLENGE }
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

final case class CodeForcesSubmissionRequest(
  contestId: Long,
  index: String,
  problemSetName: Option[String],
  language: Language,
  langVer: LanguageVersion,
  programTypeId: String
)

final class CodeForcesSubmissionAdapter(api: CodeForcesApi = CodeForcesApi) extends SubmissionAdapter {
  override type Request  = CodeForcesSubmissionRequest
  override type Response = CodeForcesSubmissionResponse

  override val codeDojo: CodeDojo = CodeDojo.CodeForces

  override def prepareRequest(dsl: DSLContext, item: ChallengeSettingsStateItem): CodeForcesSubmissionRequest =
    dsl
      .select(
        CHALLENGE.DOJOID,
        CODEFORCES_CHALLENGE.CONTESTID,
        CODEFORCES_CHALLENGE.INDEX,
        CODEFORCES_CHALLENGE.PROBLEMSETNAME,
        CHALLENGE_LANGUAGE.LANGUAGE,
        CHALLENGE_LANGUAGE.LANGUAGEVERSION
      )
      .from(CHALLENGE)
      .innerJoin(CODEFORCES_CHALLENGE)
      .on(CHALLENGE.ID.eq(CODEFORCES_CHALLENGE.ID))
      .innerJoin(CHALLENGE_LANGUAGE)
      .on(CHALLENGE.ID.eq(CHALLENGE_LANGUAGE.CHALLENGEID))
      .where(CHALLENGE.ID.eq(item.challengeId).and(CHALLENGE_LANGUAGE.ID.eq(item.challengeLanguageId)))
      .fetchOptional()
      .toScala
      .flatMap(parseRecord)
      .getOrElse(throw new IllegalStateException("Cannot find challenge data"))

  override def submit(
    request: CodeForcesSubmissionRequest,
    processedCode: String,
    ui: SubmissionUiPort
  ): Stream[IO, CodeForcesSubmissionResponse] =
    api.submitAnswer(
      request.contestId,
      request.index,
      request.problemSetName,
      request.programTypeId,
      processedCode,
      ui.requestBrowserVerification(CodeForcesSubmissionAdapter.turnstileVerificationRequest)
        .flatMap(CodeForcesSubmissionAdapter.parseTurnstilePayload)
    )

  override def persistResponse(
    dsl: DSLContext,
    submissionId: SubmissionId,
    response: CodeForcesSubmissionResponse
  ): SubmissionUpdate =
    SubmissionUpdate(response.result, response.message, response.submissionId.toString)

  override def submissionDetailUrl(request: CodeForcesSubmissionRequest, dojoSubmissionId: String): Option[String] =
    Option.when(dojoSubmissionId.nonEmpty)(
      CodeForcesSubmissionAdapter.detailUrl(request.problemSetName, request.contestId.toString, dojoSubmissionId)
    )

  private def parseRecord(record: Record): Option[CodeForcesSubmissionRequest] =
    for {
      contestId <- Option(record.get(CODEFORCES_CHALLENGE.CONTESTID)).map(_.toLong)
      index     <- Option(record.get(CODEFORCES_CHALLENGE.INDEX))
      problemset = Option(record.get(CODEFORCES_CHALLENGE.PROBLEMSETNAME))
      language <- Language.fromCIString(CIString(record.get(CHALLENGE_LANGUAGE.LANGUAGE)))
      langVer = LanguageVersion.fromString(record.get(CHALLENGE_LANGUAGE.LANGUAGEVERSION))
      programTypeId <- CodeForcesSettingsConfigurable.CODEFORCES_LANGUAGES.get((language, langVer))
    } yield CodeForcesSubmissionRequest(contestId, index, problemset, language, langVer, programTypeId)
}

object CodeForcesSubmissionAdapter {
  val TurnstileTitleKey     = "codeforces.cloudflare.turnstile"
  val TurnstileCancelledKey = "codeforces.cloudflare.cancelled"
  val TurnstileSiteKey      = "0x4AAAAAACDz1ltMYNJCAQZS"

  def detailUrl(problemSetName: Option[String], contestId: String, submissionId: String): String =
    problemSetName
      .map(name => s"https://${CodeDojo.CodeForces.domain.toString}/problemsets/$name/submission/$contestId/$submissionId")
      .getOrElse(s"https://${CodeDojo.CodeForces.domain.toString}/problemset/submission/$contestId/$submissionId")

  def turnstileVerificationRequest: BrowserVerificationRequest =
    BrowserVerificationRequest.cloudflareTurnstile(
      dojo = CodeDojo.CodeForces,
      submitPageUrl = s"https://${CodeDojo.CodeForces.domain.toString}/problemset/submit",
      titleKey = TurnstileTitleKey,
      cancelledKey = TurnstileCancelledKey,
      containerSelector = "div.turnstile-container",
      siteKey = TurnstileSiteKey,
      extraPreludeJs = "const ftaa = window._ftaa;\n   const bfaa = window._bfaa;",
      resultExprJs = """csrf + "," + turnstile + "," + ftaa + "," + bfaa""",
      logLabel = "CSRF,Turnstile,FTAA,BFAA result: "
    )

  def parseTurnstilePayload(payload: String): IO[(String, String, String, String)] =
    payload.split(",", -1) match {
      case Array(csrf, turnstile, ftaa, bfaa) if csrf.nonEmpty && turnstile.nonEmpty =>
        IO.pure((csrf, turnstile, ftaa, bfaa))
      case _ =>
        IO.raiseError(new IllegalArgumentException("Invalid CSRF and Turnstile response format"))
    }
}

class CodeForcesSubmissionService(project: Project, api: CodeForcesApi = CodeForcesApi) {
  private val adapter = new CodeForcesSubmissionAdapter(api)

  def submitCode(vf: VirtualFile): IO[Unit] =
    IntelliJSubmissionPipeline.submitVirtualFile(project, adapter, vf).void
}

object CodeForcesSubmissionService {
  def showSubmissionDetails(
    project: Project,
    problemSetName: Option[String],
    contestId: String,
    submissionId: String
  ): Unit =
    IntelliJWebPreviewOpener.openInEditorAndForget(
      project,
      CodeDojo.CodeForces,
      CodeForcesSubmissionAdapter.detailUrl(problemSetName, contestId, submissionId),
      submissionId
    )
}
