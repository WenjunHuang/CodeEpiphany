package com.wenjunhuang.codeepiphany.services.submission

import com.wenjunhuang.codeepiphany.model.*
import com.wenjunhuang.codeepiphany.model.newtypes.*
import com.wenjunhuang.codeepiphany.utils.Pagination

import java.time.LocalDateTime

enum SubmissionLogOrderBy {
  case CodeDojoField
  case LanguageField
  case DifficultyField
  case SubmissionResultField
  case SubmissionDateTimeField
}

final case class SubmissionLogCriteria(
  dojos: List[CodeDojo] = Nil,
  languages: List[Language] = Nil,
  challengeIds: List[ChallengeId] = Nil,
  challengeKeyword: Option[String] = None,
  orderBy: Option[(SubmissionLogOrderBy, OrderDirection)] = Some(
    (SubmissionLogOrderBy.SubmissionDateTimeField, OrderDirection.Descending)
  )
)

final case class SubmissionLogEntry(
  id: SubmissionId,
  challengeId: ChallengeId,
  dojo: CodeDojo,
  challengeTitle: String,
  solution: String,
  language: Language,
  languageVersion: LanguageVersion,
  difficulty: ChallengeDifficulty,
  resultMessage: String,
  result: SubmissionResult,
  submissionDateTime: Option[LocalDateTime],
  resultDateTime: Option[LocalDateTime]
)

final case class SubmissionLogPage(
  pagination: Pagination,
  items: List[SubmissionLogEntry]
)

final case class LeetCodeSubmissionMetrics(
  memory: Option[Int],
  totalCorrect: Option[Int],
  totalTestcases: Option[Int],
  statusMemory: Option[String],
  runtimePercentile: Option[Float],
  memoryPercentile: Option[Float],
  lastTestcase: Option[String],
  inputFormatted: Option[String],
  expectedOutput: Option[String],
  codeOutput: Option[String],
  stdOutput: Option[String],
  statusRuntime: Option[String]
)

final case class HackerRankSubmissionCaseDetail(
  id: Long,
  num: Int,
  testcaseMessage: Option[String],
  stdIn: Option[String],
  expectedOutput: Option[String],
  codecheckerSignal: Option[Int],
  codecheckerTime: Option[Float],
  testcaseStatus: Option[Int]
) {
  def isPassed: Boolean = testcaseStatus.contains(1)
}

enum SubmissionPlatformDetail {
  case LeetCode(metrics: Option[LeetCodeSubmissionMetrics])
  case HackerRank(contestSlug: Option[String], cases: List[HackerRankSubmissionCaseDetail])
  case CodeForces(contestId: Option[Long], problemIndex: Option[String], problemsetName: Option[String])
  case AtCoder(contestId: Option[String], problemId: String, problemIndex: Option[String])
  case LuoGu
}

object SubmissionPlatformDetail {
  extension (detail: SubmissionPlatformDetail.HackerRank) {
    def passedCaseCount: Int = detail.cases.count(_.isPassed)
    def totalCaseCount: Int  = detail.cases.size
  }
}

final case class SubmissionDetail(
  id: SubmissionId,
  dojo: CodeDojo,
  challengeId: ChallengeId,
  challengeTitle: String,
  challengeSlug: String,
  challengeDojoId: String,
  solutionId: SolutionId,
  solutionTitle: Option[String],
  challengeLanguageId: ChallengeLanguageId,
  language: Language,
  languageVersion: LanguageVersion,
  dojoSubmissionId: Option[String],
  submitDateTime: Option[LocalDateTime],
  resultDateTime: Option[LocalDateTime],
  localCode: String,
  submitCode: String,
  result: SubmissionResult,
  score: Option[String],
  message: String,
  detailUrl: Option[String],
  platformDetail: SubmissionPlatformDetail
)
