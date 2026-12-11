package com.wenjunhuang.codeepiphany.leetcode.services

import cats.effect.IO
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import com.wenjunhuang.codeepiphany.PluginBundle
import com.wenjunhuang.codeepiphany.database.Tables.{ CHALLENGE, CHALLENGE_LANGUAGE, LEETCODE_CHALLENGE, LEETCODE_SUBMISSION }
import com.wenjunhuang.codeepiphany.leetcode.models.*
import com.wenjunhuang.codeepiphany.leetcode.models.submitAnswer.LeetCodeSubmitAnswerResult
import com.wenjunhuang.codeepiphany.leetcode.models.submitAnswer.LeetCodeSubmitAnswerResult.{
  Pending,
  Started,
  Success
}
import com.wenjunhuang.codeepiphany.model.{ Language, LanguageVersion, SubmissionResult }
import com.wenjunhuang.codeepiphany.model.SubmissionResult.Processing
import com.wenjunhuang.codeepiphany.model.newtypes.SubmissionId
import com.wenjunhuang.codeepiphany.services.IntelliJWebPreviewOpener
import com.wenjunhuang.codeepiphany.services.submission.{
  IntelliJSubmissionPipeline,
  SubmissionAdapter,
  SubmissionUiPort,
  SubmissionUpdate
}
import com.wenjunhuang.codeepiphany.settings.ChallengeSettings.ChallengeSettingsStateItem
import com.wenjunhuang.codeepiphany.utils.Tabulator
import fs2.Stream
import org.jooq.{ DSLContext, Record }
import org.typelevel.ci.CIString

import scala.jdk.OptionConverters.*

final case class LeetCodeSubmissionRequest(
  questionId: String,
  questionSlug: String,
  language: Language,
  languageVersion: LanguageVersion
)

final class LeetCodeSubmissionAdapter(
  override val codeDojo: LeetCodeDojo,
  api: LeetCodeApi
) extends SubmissionAdapter {
  def this(codeDojo: LeetCodeDojo) = this(codeDojo, LeetCodeApi(codeDojo))

  override type Request  = LeetCodeSubmissionRequest
  override type Response = LeetCodeSubmitAnswerResult

  override def prepareRequest(dsl: DSLContext, item: ChallengeSettingsStateItem): LeetCodeSubmissionRequest =
    dsl
      .select(
        CHALLENGE.SLUG,
        CHALLENGE.DOJOID,
        LEETCODE_CHALLENGE.TESTCASE,
        CHALLENGE_LANGUAGE.LANGUAGE,
        CHALLENGE_LANGUAGE.LANGUAGEVERSION
      )
      .from(CHALLENGE)
      .innerJoin(LEETCODE_CHALLENGE)
      .on(CHALLENGE.ID.eq(LEETCODE_CHALLENGE.ID))
      .innerJoin(CHALLENGE_LANGUAGE)
      .on(CHALLENGE.ID.eq(CHALLENGE_LANGUAGE.CHALLENGEID))
      .where(CHALLENGE.ID.eq(item.challengeId).and(CHALLENGE_LANGUAGE.ID.eq(item.challengeLanguageId)))
      .fetchOptional()
      .toScala
      .flatMap(parseLeetCodeRecord)
      .getOrElse(throw new IllegalStateException("LeetCode challenge data not found"))

  override def submit(
    request: LeetCodeSubmissionRequest,
    processedCode: String,
    ui: SubmissionUiPort
  ): Stream[IO, LeetCodeSubmitAnswerResult] =
    api.submitAnswer(
      request.questionId,
      request.questionSlug,
      request.language,
      request.languageVersion,
      processedCode
    )

  override def persistResponse(
    dsl: DSLContext,
    submissionId: SubmissionId,
    response: LeetCodeSubmitAnswerResult
  ): SubmissionUpdate =
    response match
      case started: Started =>
        SubmissionUpdate(Processing, "", started.leetCodeSubmissionId)
      case pending: Pending =>
        SubmissionUpdate(Processing, "", pending.leetCodeSubmissionId)
      case success: Success =>
        val record = dsl
          .selectFrom(LEETCODE_SUBMISSION)
          .where(LEETCODE_SUBMISSION.ID.eq(submissionId.value))
          .fetchOptional()
          .toScala
          .getOrElse(dsl.newRecord(LEETCODE_SUBMISSION).setId(submissionId.value))
          .setExpectedoutput(success.expectedOutput.orNull)
          .setInputformatted(success.inputFormatted.orNull)
          .setLasttestcase(success.lastTestcase.orNull)
          .setMemory(Int.box(success.memory))
          .setMemorypercentile(success.memoryPercentile.map(Float.box).orNull)
          .setRuntimepercentile(success.runtimePercentile.map(Float.box).orNull)
          .setStatusmemory(success.statusMemory)
          .setTotalcorrect(success.totalCorrect.map(Int.box).orNull)
          .setTotaltestcases(success.totalTestcases.map(Int.box).orNull)
          .setStatusruntime(success.statusRuntime)
          .setCodeoutput(success.codeOutput.orNull)
          .setStdoutput(success.stdOutput.orNull)
        record.store()

        val result = codeDojo.fromLeetCodeRunResult(success.statusMsg, None)
        val msg = result match
          case SubmissionResult.Success =>
            formatSuccessMetrics(success)
          case SubmissionResult.Failure =>
            formatFailureDetails(success)
          case _ =>
            formatErrorMessage(result, success)
        SubmissionUpdate(result, msg, success.submissionId)

  override def submissionDetailUrl(request: LeetCodeSubmissionRequest, dojoSubmissionId: String): Option[String] =
    Option.when(dojoSubmissionId.nonEmpty)(
      LeetCodeSubmissionAdapter.detailUrl(codeDojo, request.questionSlug, dojoSubmissionId)
    )

  private def formatSuccessMetrics(response: LeetCodeSubmitAnswerResult.Success): String =
    Tabulator.format(
      List("Metric", "Value"),
      List("Runtime", f"${response.statusRuntime} (Beats ${response.runtimePercentile.getOrElse(0.0f)}%.2f%%)"),
      List("Memory", f"${response.statusMemory} (Beats ${response.memoryPercentile.getOrElse(0.0f)}%.2f%%)")
    )

  private def formatFailureDetails(response: LeetCodeSubmitAnswerResult.Success): String =
    s"""
       |-------------------------
       |${PluginBundle.message("leetcode.submissionResult.wrongAnswer.input.text")}:
       |${response.input.getOrElse("")}
       |-------------------------
       |${PluginBundle.message("leetcode.submissionResult.wrongAnswer.output.text")}:
       |${response.codeOutput.getOrElse("")}
       |-------------------------
       |${PluginBundle.message("leetcode.submissionResult.wrongAnswer.expected.text")}:
       |${response.expectedOutput.getOrElse("")}
       |""".stripMargin

  private def parseLeetCodeRecord(record: Record): Option[LeetCodeSubmissionRequest] =
    for {
      dojoId <- Option(record.get(CHALLENGE.DOJOID))
      language <- Option(record.get(CHALLENGE_LANGUAGE.LANGUAGE))
        .flatMap(lang => Language.fromCIString(CIString(lang)))
      langVer = LanguageVersion.fromString(Option(record.get(CHALLENGE_LANGUAGE.LANGUAGEVERSION)).getOrElse(""))
      slug <- Option(record.get(CHALLENGE.SLUG))
    } yield LeetCodeSubmissionRequest(dojoId, slug, language, langVer)

  private def formatErrorMessage(result: SubmissionResult, response: LeetCodeSubmitAnswerResult.Success): String =
    result match {
      case SubmissionResult.CompilationError =>
        response.fullCompileError.orElse(response.compileError).getOrElse(response.statusMsg)
      case SubmissionResult.RuntimeError =>
        response.fullRuntimeError.orElse(response.runtimeError).getOrElse(response.statusMsg)
      case _ =>
        response.statusMsg
    }
}

object LeetCodeSubmissionAdapter {
  def detailUrl(codeDojo: LeetCodeDojo, challengeSlug: String, submissionId: String): String =
    s"https://${codeDojo.domain.toString}/problems/$challengeSlug/submissions/$submissionId/"
}

class LeetCodeSubmissionService(
  project: Project,
  myLeetCode: LeetCodeDojo,
  api: LeetCodeApi
) {
  def this(project: Project, myLeetCode: LeetCodeDojo) =
    this(project, myLeetCode, LeetCodeApi(myLeetCode))

  private val adapter = new LeetCodeSubmissionAdapter(myLeetCode, api)

  def submitCode(vf: VirtualFile): IO[Unit] =
    IntelliJSubmissionPipeline.submitVirtualFile(project, adapter, vf).void
}

object LeetCodeSubmissionService {
  def showSubmissionDetails(
    project: Project,
    codeDojo: LeetCodeDojo,
    challengeSlug: String,
    submissionId: String
  ): Unit =
    IntelliJWebPreviewOpener.openInEditorAndForget(
      project,
      codeDojo,
      LeetCodeSubmissionAdapter.detailUrl(codeDojo, challengeSlug, submissionId),
      submissionId
    )
}
