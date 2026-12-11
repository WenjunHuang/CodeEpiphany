package com.wenjunhuang.codeepiphany.hackerrank.services

import cats.effect.IO
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import com.wenjunhuang.codeepiphany.database.Tables.{
  CHALLENGE,
  CHALLENGE_LANGUAGE,
  HACKERRANK_CHALLENGE,
  HACKERRANK_SUBMISSION_CASE
}
import com.wenjunhuang.codeepiphany.hackerrank.models.{ HackerRankContest, HackerRankSubmissionResponse }
import com.wenjunhuang.codeepiphany.model.{ CodeDojo, Language, LanguageVersion, SubmissionResult }
import com.wenjunhuang.codeepiphany.model.newtypes.SubmissionId
import com.wenjunhuang.codeepiphany.services.IntelliJWebPreviewOpener
import com.wenjunhuang.codeepiphany.services.submission.{
  IntelliJSubmissionPipeline,
  SubmissionAdapter,
  SubmissionUiPort,
  SubmissionUpdate
}
import com.wenjunhuang.codeepiphany.settings.ChallengeSettings.ChallengeSettingsStateItem
import com.wenjunhuang.codeepiphany.utils.IdGenerator
import fs2.Stream
import org.jooq.{ DSLContext, Record }
import org.typelevel.ci.CIString

import scala.jdk.OptionConverters.*

final case class HackerRankSubmissionRequest(
  contest: HackerRankContest,
  language: Language,
  languageVersion: LanguageVersion,
  slug: String
)

final class HackerRankSubmissionAdapter(api: HackerRankApi = HackerRankApi) extends SubmissionAdapter {
  override type Request  = HackerRankSubmissionRequest
  override type Response = HackerRankSubmissionResponse

  override val codeDojo: CodeDojo = CodeDojo.HackerRank

  override def prepareRequest(dsl: DSLContext, item: ChallengeSettingsStateItem): HackerRankSubmissionRequest =
    dsl
      .select(
        CHALLENGE.SLUG,
        HACKERRANK_CHALLENGE.CONTESTSLUG,
        CHALLENGE_LANGUAGE.LANGUAGE,
        CHALLENGE_LANGUAGE.LANGUAGEVERSION
      )
      .from(CHALLENGE)
      .innerJoin(HACKERRANK_CHALLENGE)
      .on(CHALLENGE.ID.eq(HACKERRANK_CHALLENGE.ID))
      .innerJoin(CHALLENGE_LANGUAGE)
      .on(CHALLENGE.ID.eq(CHALLENGE_LANGUAGE.CHALLENGEID))
      .where(CHALLENGE.ID.eq(item.challengeId).and(CHALLENGE_LANGUAGE.ID.eq(item.challengeLanguageId)))
      .fetchOptional()
      .toScala
      .flatMap(parseHackerRankRecord)
      .getOrElse(throw new IllegalStateException("HackerRank challenge data not found"))

  override def submit(
    request: HackerRankSubmissionRequest,
    processedCode: String,
    ui: SubmissionUiPort
  ): Stream[IO, HackerRankSubmissionResponse] =
    api.submitAnswer(
      request.slug,
      request.contest,
      request.language,
      request.languageVersion,
      processedCode
    )

  override def persistResponse(
    dsl: DSLContext,
    submissionId: SubmissionId,
    response: HackerRankSubmissionResponse
  ): SubmissionUpdate = {
    dsl
      .deleteFrom(HACKERRANK_SUBMISSION_CASE)
      .where(HACKERRANK_SUBMISSION_CASE.SUBMISSIONID.eq(submissionId.value))
      .execute()

    val result = HackerRankSubmissionAdapter.toSubmissionResult(response.status)
    val message =
      if result == SubmissionResult.CompilationError then
        response.compileMessage.filter(_.nonEmpty).getOrElse(response.status)
      else response.status

    response.codecheckerSignal
      .zip(response.codecheckerTime)
      .zip(response.testcaseMessage)
      .zip(response.testcaseStatus)
      .map { case (((signal, time), tcMessage), status) => (signal, time, tcMessage, status) }
      .zipWithIndex
      .foreach { case ((signal, time, tcMessage, status), index) =>
        val testcaseRecord = dsl
          .newRecord(HACKERRANK_SUBMISSION_CASE)
          .setId(IdGenerator.nextId())
          .setSubmissionid(submissionId.value)
          .setTestcasemessage(tcMessage)
          .setNum(Int.box(index))
          .setTestcasestatus(Int.box(status))
          .setCodecheckersignal(Int.box(signal))
          .setCodecheckertime(Float.box(time.bigDecimal.floatValue()))
        testcaseRecord.store()
      }

    SubmissionUpdate(result, message, response.id.toString)
  }

  override def submissionDetailUrl(request: HackerRankSubmissionRequest, dojoSubmissionId: String): Option[String] =
    Option.when(dojoSubmissionId.nonEmpty)(
      HackerRankSubmissionAdapter.detailUrl(request.contest, request.slug, dojoSubmissionId)
    )

  private def parseHackerRankRecord(record: Record): Option[HackerRankSubmissionRequest] =
    for {
      challengeSlug <- Option(record.get(CHALLENGE.SLUG))
      contestSlug <- Option(record.get(HACKERRANK_CHALLENGE.CONTESTSLUG))
        .flatMap(it => HackerRankContest.fromCIString(CIString(it)))
      language <- Option(record.get(CHALLENGE_LANGUAGE.LANGUAGE))
        .flatMap(it => Language.fromCIString(CIString(it)))
      langVer <- Option(record.get(CHALLENGE_LANGUAGE.LANGUAGEVERSION))
    } yield HackerRankSubmissionRequest(contestSlug, language, LanguageVersion.fromString(langVer), challengeSlug)
}

object HackerRankSubmissionAdapter {
  def toSubmissionResult(status: String): SubmissionResult = {
    val ci = CIString(status)
    if ci.contains(CIString("Accepted")) then SubmissionResult.Success
    else if ci.contains(CIString("Wrong Answer")) then SubmissionResult.Failure
    else if ci.contains(CIString("Compilation error")) then SubmissionResult.CompilationError
    else if ci.contains(CIString("Terminated due to timeout")) then SubmissionResult.Timeout
    else if ci.contains(CIString("Processing")) then SubmissionResult.Processing
    else if ci.contains(CIString("Runtime Error")) then SubmissionResult.RuntimeError
    else SubmissionResult.Unknown
  }

  def detailUrl(contestSlug: Option[String], challengeSlug: String, submissionId: String): String =
    contestSlug match {
      case Some(slug) =>
        s"https://${CodeDojo.HackerRank.domain.toString}/contests/$slug/challenges/$challengeSlug/submissions/code/$submissionId"
      case None =>
        s"https://${CodeDojo.HackerRank.domain.toString}/challenges/$challengeSlug/submissions/code/$submissionId"
    }

  def detailUrl(contest: HackerRankContest, challengeSlug: String, submissionId: String): String =
    detailUrl(
      contest match {
        case HackerRankContest.Master       => None
        case HackerRankContest.ProjectEuler => Some(HackerRankContest.ProjectEuler.slug)
      },
      challengeSlug,
      submissionId
    )
}

class HackerRankSubmissionService(project: Project, api: HackerRankApi = HackerRankApi) {
  private val adapter = new HackerRankSubmissionAdapter(api)

  def submitCode(vf: VirtualFile): IO[Unit] =
    IntelliJSubmissionPipeline.submitVirtualFile(project, adapter, vf).void
}

object HackerRankSubmissionService {
  def showSubmissionDetails(
    project: Project,
    contestSlug: Option[String],
    challengeSlug: String,
    submissionId: String
  ): Unit =
    IntelliJWebPreviewOpener.openInEditorAndForget(
      project,
      CodeDojo.HackerRank,
      HackerRankSubmissionAdapter.detailUrl(contestSlug, challengeSlug, submissionId),
      submissionId
    )
}
