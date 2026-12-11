package com.wenjunhuang.codeepiphany.services.submission

import cats.effect.{ IO, Resource }
import cats.effect.std.Queue
import cats.syntax.all.*
import com.wenjunhuang.codeepiphany.atcoder.services.AtCoderSubmissionAdapter
import com.wenjunhuang.codeepiphany.codeforces.services.CodeForcesSubmissionAdapter
import com.wenjunhuang.codeepiphany.database.Tables.*
import com.wenjunhuang.codeepiphany.hackerrank.models.HackerRankContest
import com.wenjunhuang.codeepiphany.hackerrank.services.HackerRankSubmissionAdapter
import com.wenjunhuang.codeepiphany.leetcode.services.LeetCodeSubmissionAdapter
import com.wenjunhuang.codeepiphany.luogu.services.LuoGuSubmissionAdapter
import com.wenjunhuang.codeepiphany.model.{
  ChallengeDifficulty,
  CodeDojo,
  Language,
  LanguageVersion,
  OrderDirection,
  SubmissionResult
}
import com.wenjunhuang.codeepiphany.model.newtypes.{ ChallengeId, ChallengeLanguageId, SolutionId, SubmissionId }
import com.wenjunhuang.codeepiphany.utils.{ CancellableStream, Pagination }
import fs2.Stream
import org.jooq.{ Condition, DSLContext, OrderField, Record, SelectLimitStep }
import org.jooq.impl.DSL
import org.typelevel.ci.CIString

import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*
import scala.jdk.OptionConverters.*

final class SubmissionHistoryQuery(dslContextResource: Resource[IO, DSLContext]) {

  def findAvailableLanguages: IO[List[Language]] =
    dslContextResource.use { dsl =>
      IO.blocking(SubmissionHistoryQuery.findAvailableLanguages(dsl))
    }

  def searchSubmissionLog(
    criteria: SubmissionLogCriteria,
    pagination: Pagination
  ): IO[SubmissionLogPage] =
    dslContextResource.use { dsl =>
      IO.blocking(SubmissionHistoryQuery.searchSubmissionLog(dsl, criteria, pagination))
    }

  def findSubmissionDetail(submissionId: SubmissionId): IO[Option[SubmissionDetail]] =
    dslContextResource.use { dsl =>
      IO.blocking(SubmissionHistoryQuery.findSubmissionDetail(dsl, submissionId))
    }

  def detailSelectionStream(
    onDetail: Option[SubmissionDetail] => IO[Unit],
    onError: Throwable => IO[Unit] = _ => IO.unit,
    debounceTime: FiniteDuration = SubmissionHistoryQuery.DefaultSelectionDebounce
  ): Resource[IO, Queue[IO, Option[Option[SubmissionId]]]] =
    SubmissionHistoryQuery.detailSelectionStream(
      loadDetail = findSubmissionDetail,
      onDetail = onDetail,
      onError = onError,
      debounceTime = debounceTime
    )
}

object SubmissionHistoryQuery {
  val DefaultSelectionDebounce: FiniteDuration = 200.millis

  def fromDSLContext(dsl: DSLContext): SubmissionHistoryQuery =
    new SubmissionHistoryQuery(Resource.pure[IO, DSLContext](dsl))

  def detailSelectionStream(
    loadDetail: SubmissionId => IO[Option[SubmissionDetail]],
    onDetail: Option[SubmissionDetail] => IO[Unit],
    onError: Throwable => IO[Unit] = _ => IO.unit,
    debounceTime: FiniteDuration = DefaultSelectionDebounce
  ): Resource[IO, Queue[IO, Option[Option[SubmissionId]]]] =
    CancellableStream.setup[Option[SubmissionId], Unit](debounceTime) { ctx =>
      val stream = ctx.value match {
        case Some(submissionId) =>
          Stream
            .eval(loadDetail(submissionId))
            .evalTap { detail =>
              ctx.signal.get.ifM(IO.unit, onDetail(detail))
            }
        case None =>
          Stream.eval(ctx.signal.get.ifM(IO.unit, onDetail(None)))
      }
      stream
        .interruptWhen(ctx.signal)
        .compile
        .drain
        .handleErrorWith(onError)
    }

  def findAvailableLanguages(dsl: DSLContext): List[Language] =
    dsl
      .selectDistinct(CHALLENGE_LANGUAGE.LANGUAGE)
      .from(CHALLENGE_LANGUAGE)
      .orderBy(CHALLENGE_LANGUAGE.LANGUAGE.asc())
      .fetch()
      .asScala
      .flatMap { record =>
        Option(record.get(CHALLENGE_LANGUAGE.LANGUAGE))
          .flatMap(lang => Language.fromCIString(CIString(lang)))
      }
      .distinct
      .toList

  def searchSubmissionLog(
    dsl: DSLContext,
    criteria: SubmissionLogCriteria,
    pagination: Pagination
  ): SubmissionLogPage = {
    val conditions  = buildConditions(criteria)
    val whereClause = if conditions.isEmpty then DSL.trueCondition() else DSL.and(conditions.asJava)

    val total = Option(
      dsl
        .selectCount()
        .from(SOLUTION_SUBMISSION)
        .innerJoin(SOLUTION)
        .on(SOLUTION_SUBMISSION.SOLUTIONID.eq(SOLUTION.ID))
        .innerJoin(CHALLENGE_LANGUAGE)
        .on(SOLUTION_SUBMISSION.CHALLENGELANGUAGEID.eq(CHALLENGE_LANGUAGE.ID))
        .innerJoin(CHALLENGE)
        .on(CHALLENGE_LANGUAGE.CHALLENGEID.eq(CHALLENGE.ID))
        .where(whereClause)
        .fetchOne(0, classOf[Integer])
    ).map(_.intValue()).getOrElse(0)

    val selectBase = dsl
      .select(
        SOLUTION_SUBMISSION.ID,
        CHALLENGE.ID,
        CHALLENGE.DOJO,
        CHALLENGE.TITLE,
        SOLUTION.TITLE,
        CHALLENGE_LANGUAGE.LANGUAGE,
        CHALLENGE_LANGUAGE.LANGUAGEVERSION,
        CHALLENGE.DIFFICULTY,
        SOLUTION_SUBMISSION.MESSAGE,
        SOLUTION_SUBMISSION.RESULT,
        SOLUTION_SUBMISSION.SUBMITDATETIME,
        SOLUTION_SUBMISSION.RESULTDATETIME
      )
      .from(SOLUTION_SUBMISSION)
      .innerJoin(SOLUTION)
      .on(SOLUTION_SUBMISSION.SOLUTIONID.eq(SOLUTION.ID))
      .innerJoin(CHALLENGE_LANGUAGE)
      .on(SOLUTION_SUBMISSION.CHALLENGELANGUAGEID.eq(CHALLENGE_LANGUAGE.ID))
      .innerJoin(CHALLENGE)
      .on(CHALLENGE_LANGUAGE.CHALLENGEID.eq(CHALLENGE.ID))
      .where(whereClause)

    val orderFields = buildOrderFields(criteria.orderBy)
    val ordered: SelectLimitStep[?] =
      if orderFields.isEmpty then selectBase
      else selectBase.orderBy(orderFields.asJava)

    val items = ordered
      .limit(pagination.offset, pagination.limit)
      .fetch()
      .asScala
      .flatMap(parseLogEntry)
      .toList

    SubmissionLogPage(
      pagination = pagination.copy(totalSize = total),
      items = items
    )
  }

  def findSubmissionDetail(dsl: DSLContext, submissionId: SubmissionId): Option[SubmissionDetail] =
    dsl
      .select(
        SOLUTION_SUBMISSION.ID,
        SOLUTION_SUBMISSION.DOJOSUBMISSIONID,
        SOLUTION_SUBMISSION.SUBMITDATETIME,
        SOLUTION_SUBMISSION.LOCALCODE,
        SOLUTION_SUBMISSION.SUBMITCODE,
        SOLUTION_SUBMISSION.RESULT,
        SOLUTION_SUBMISSION.SOLUTIONID,
        SOLUTION_SUBMISSION.CHALLENGELANGUAGEID,
        SOLUTION_SUBMISSION.SCORE,
        SOLUTION_SUBMISSION.MESSAGE,
        SOLUTION_SUBMISSION.RESULTDATETIME,
        SOLUTION.TITLE,
        CHALLENGE_LANGUAGE.LANGUAGE,
        CHALLENGE_LANGUAGE.LANGUAGEVERSION,
        CHALLENGE.ID,
        CHALLENGE.TITLE,
        CHALLENGE.SLUG,
        CHALLENGE.DOJO,
        CHALLENGE.DOJOID
      )
      .from(SOLUTION_SUBMISSION)
      .innerJoin(CHALLENGE_LANGUAGE)
      .on(SOLUTION_SUBMISSION.CHALLENGELANGUAGEID.eq(CHALLENGE_LANGUAGE.ID))
      .innerJoin(CHALLENGE)
      .on(CHALLENGE_LANGUAGE.CHALLENGEID.eq(CHALLENGE.ID))
      .leftJoin(SOLUTION)
      .on(SOLUTION_SUBMISSION.SOLUTIONID.eq(SOLUTION.ID))
      .where(SOLUTION_SUBMISSION.ID.eq(submissionId.value))
      .fetchOptional()
      .toScala
      .flatMap { record =>
        val maybeLanguage =
          Option(record.get(CHALLENGE_LANGUAGE.LANGUAGE)).flatMap(l => Language.fromCIString(CIString(l)))
        val maybeDojo =
          Option(record.get(CHALLENGE.DOJO)).flatMap(d => CodeDojo.fromCIString(CIString(d)))

        (maybeLanguage, maybeDojo).mapN { (language, dojo) =>
          val challengeId      = ChallengeId(record.get(CHALLENGE.ID).toLong)
          val challengeTitle   = Option(record.get(CHALLENGE.TITLE)).getOrElse("")
          val challengeSlug    = Option(record.get(CHALLENGE.SLUG)).getOrElse("")
          val challengeDojoId  = Option(record.get(CHALLENGE.DOJOID)).getOrElse("")
          val solutionId       = SolutionId(record.get(SOLUTION_SUBMISSION.SOLUTIONID).toLong)
          val solutionTitle    = Option(record.get(SOLUTION.TITLE))
          val challengeLangId  = ChallengeLanguageId(record.get(SOLUTION_SUBMISSION.CHALLENGELANGUAGEID).toLong)
          val languageVersion  = LanguageVersion.fromString(Option(record.get(CHALLENGE_LANGUAGE.LANGUAGEVERSION)).getOrElse(""))
          val dojoSubmissionId = Option(record.get(SOLUTION_SUBMISSION.DOJOSUBMISSIONID)).map(_.trim).filter(_.nonEmpty)
          val submitDateTime   = Option(record.get(SOLUTION_SUBMISSION.SUBMITDATETIME))
          val resultDateTime   = Option(record.get(SOLUTION_SUBMISSION.RESULTDATETIME))
          val localCode        = Option(record.get(SOLUTION_SUBMISSION.LOCALCODE)).getOrElse("")
          val submitCode       = Option(record.get(SOLUTION_SUBMISSION.SUBMITCODE)).getOrElse("")
          val result = Option(record.get(SOLUTION_SUBMISSION.RESULT))
            .flatMap(r => SubmissionResult.fromCIString(CIString(r)))
            .getOrElse(SubmissionResult.Unknown)
          val score   = Option(record.get(SOLUTION_SUBMISSION.SCORE))
          val message = Option(record.get(SOLUTION_SUBMISSION.MESSAGE)).getOrElse("")

          val (detailUrl, platformDetail) = hydratePlatformDetail(
            dsl = dsl,
            dojo = dojo,
            submissionId = submissionId,
            challengeId = challengeId,
            challengeSlug = challengeSlug,
            challengeDojoId = challengeDojoId,
            dojoSubmissionId = dojoSubmissionId
          )

          SubmissionDetail(
            id = submissionId,
            dojo = dojo,
            challengeId = challengeId,
            challengeTitle = challengeTitle,
            challengeSlug = challengeSlug,
            challengeDojoId = challengeDojoId,
            solutionId = solutionId,
            solutionTitle = solutionTitle,
            challengeLanguageId = challengeLangId,
            language = language,
            languageVersion = languageVersion,
            dojoSubmissionId = dojoSubmissionId,
            submitDateTime = submitDateTime,
            resultDateTime = resultDateTime,
            localCode = localCode,
            submitCode = submitCode,
            result = result,
            score = score,
            message = message,
            detailUrl = detailUrl,
            platformDetail = platformDetail
          )
        }
      }

  private def hydratePlatformDetail(
    dsl: DSLContext,
    dojo: CodeDojo,
    submissionId: SubmissionId,
    challengeId: ChallengeId,
    challengeSlug: String,
    challengeDojoId: String,
    dojoSubmissionId: Option[String]
  ): (Option[String], SubmissionPlatformDetail) =
    dojo match {
      case lcDojo @ (CodeDojo.LeetCode | CodeDojo.LeetCodeCN) =>
        val metrics = dsl
          .selectFrom(LEETCODE_SUBMISSION)
          .where(LEETCODE_SUBMISSION.ID.eq(submissionId.value))
          .fetchOptional()
          .toScala
          .map { r =>
            LeetCodeSubmissionMetrics(
              memory = Option(r.getMemory).map(_.intValue()),
              totalCorrect = Option(r.getTotalcorrect).map(_.intValue()),
              totalTestcases = Option(r.getTotaltestcases).map(_.intValue()),
              statusMemory = Option(r.getStatusmemory),
              runtimePercentile = Option(r.getRuntimepercentile).map(_.floatValue()),
              memoryPercentile = Option(r.getMemorypercentile).map(_.floatValue()),
              lastTestcase = Option(r.getLasttestcase),
              inputFormatted = Option(r.getInputformatted),
              expectedOutput = Option(r.getExpectedoutput),
              codeOutput = Option(r.getCodeoutput),
              stdOutput = Option(r.getStdoutput),
              statusRuntime = Option(r.getStatusruntime)
            )
          }
        val url = dojoSubmissionId
          .filter(_ => challengeSlug.nonEmpty)
          .map(subId => LeetCodeSubmissionAdapter.detailUrl(lcDojo, challengeSlug, subId))
        (url, SubmissionPlatformDetail.LeetCode(metrics))

      case CodeDojo.HackerRank =>
        val cases = dsl
          .selectFrom(HACKERRANK_SUBMISSION_CASE)
          .where(HACKERRANK_SUBMISSION_CASE.SUBMISSIONID.eq(submissionId.value))
          .orderBy(HACKERRANK_SUBMISSION_CASE.NUM.asc(), HACKERRANK_SUBMISSION_CASE.ID.asc())
          .fetch()
          .asScala
          .map { r =>
            HackerRankSubmissionCaseDetail(
              id = r.getId.toLong,
              num = Option(r.getNum).map(_.intValue()).getOrElse(0),
              testcaseMessage = Option(r.getTestcasemessage),
              stdIn = Option(r.getStdin),
              expectedOutput = Option(r.getExpectedoutput),
              codecheckerSignal = Option(r.getCodecheckersignal).map(_.intValue()),
              codecheckerTime = Option(r.getCodecheckertime).map(_.floatValue()),
              testcaseStatus = Option(r.getTestcasestatus).map(_.intValue())
            )
          }
          .toList

        val contestSlug = dsl
          .selectFrom(HACKERRANK_CHALLENGE)
          .where(HACKERRANK_CHALLENGE.ID.eq(challengeId.value))
          .fetchOptional()
          .toScala
          .flatMap { r =>
            Option(r.getContest).filter(_.nonEmpty).orElse(Option(r.getContestslug).filter(_.nonEmpty))
          }
          .flatMap(contest => HackerRankContest.fromCIString(CIString(contest)))
          .flatMap {
            case HackerRankContest.Master           => None
            case p @ HackerRankContest.ProjectEuler => Some(p.slug)
          }

        val url = dojoSubmissionId
          .filter(_ => challengeSlug.nonEmpty)
          .map(subId => HackerRankSubmissionAdapter.detailUrl(contestSlug, challengeSlug, subId))
        (url, SubmissionPlatformDetail.HackerRank(contestSlug = contestSlug, cases = cases))

      case CodeDojo.CodeForces =>
        val cfChallenge = dsl
          .selectFrom(CODEFORCES_CHALLENGE)
          .where(CODEFORCES_CHALLENGE.ID.eq(challengeId.value))
          .fetchOptional()
          .toScala
        val contestId      = cfChallenge.flatMap(r => Option(r.getContestid).map(_.toLong))
        val problemIndex   = cfChallenge.flatMap(r => Option(r.getIndex).filter(_.nonEmpty))
        val problemsetName = cfChallenge.flatMap(r => Option(r.getProblemsetname).filter(_.nonEmpty))
        val url = (dojoSubmissionId, contestId).mapN { (subId, cid) =>
          CodeForcesSubmissionAdapter.detailUrl(problemsetName, cid.toString, subId)
        }
        (url, SubmissionPlatformDetail.CodeForces(contestId, problemIndex, problemsetName))

      case CodeDojo.AtCoder =>
        val acChallenge = dsl
          .selectFrom(ATCODER_CHALLENGE)
          .where(ATCODER_CHALLENGE.ID.eq(challengeId.value))
          .fetchOptional()
          .toScala
        val contestId    = acChallenge.flatMap(r => Option(r.getContestid).filter(_.nonEmpty))
        val problemIndex = acChallenge.flatMap(r => Option(r.getProblemindex).filter(_.nonEmpty))
        val url = (dojoSubmissionId, contestId).mapN { (subId, cid) =>
          AtCoderSubmissionAdapter.detailUrl(cid, subId)
        }
        (
          url,
          SubmissionPlatformDetail.AtCoder(
            contestId = contestId,
            problemId = challengeDojoId,
            problemIndex = problemIndex
          )
        )

      case CodeDojo.LuoGu =>
        val url = dojoSubmissionId.map(LuoGuSubmissionAdapter.detailUrl)
        (url, SubmissionPlatformDetail.LuoGu)
    }

  private def buildConditions(criteria: SubmissionLogCriteria): List[Condition] = {
    val dojoCond =
      Option.when(criteria.dojos.nonEmpty)(
        DSL.lower(CHALLENGE.DOJO).in(criteria.dojos.map(_.value.toLowerCase).asJava)
      )
    val languageCond =
      Option.when(criteria.languages.nonEmpty)(
        DSL.lower(CHALLENGE_LANGUAGE.LANGUAGE).in(criteria.languages.map(_.value.toLowerCase).asJava)
      )
    val challengeIdCond =
      Option.when(criteria.challengeIds.nonEmpty)(
        CHALLENGE.ID.in(criteria.challengeIds.map(id => Long.box(id.value)).asJava)
      )
    val challengeKeywordCond =
      criteria.challengeKeyword
        .map(_.trim)
        .filter(_.nonEmpty)
        .map { keyword =>
          CHALLENGE.TITLE
            .containsIgnoreCase(keyword)
            .or(CHALLENGE.SLUG.containsIgnoreCase(keyword))
            .or(CHALLENGE.DOJOID.containsIgnoreCase(keyword))
        }
    List(dojoCond, languageCond, challengeIdCond, challengeKeywordCond).flatten
  }

  private def buildOrderFields(orderBy: Option[(SubmissionLogOrderBy, OrderDirection)]): List[OrderField[?]] =
    orderBy match {
      case None => Nil
      case Some((field, direction)) =>
        val primary = field match {
          case SubmissionLogOrderBy.CodeDojoField =>
            direction.toJooqSortField(CHALLENGE.DOJO)
          case SubmissionLogOrderBy.LanguageField =>
            direction.toJooqSortField(CHALLENGE_LANGUAGE.LANGUAGE)
          case SubmissionLogOrderBy.DifficultyField =>
            direction.toJooqSortField(CHALLENGE.DIFFICULTY)
          case SubmissionLogOrderBy.SubmissionResultField =>
            direction.toJooqSortField(SOLUTION_SUBMISSION.RESULT)
          case SubmissionLogOrderBy.SubmissionDateTimeField =>
            direction.toJooqSortField(SOLUTION_SUBMISSION.SUBMITDATETIME)
        }
        List(primary, SOLUTION_SUBMISSION.ID.desc())
    }

  private def parseLogEntry(record: Record): Option[SubmissionLogEntry] =
    for {
      id          <- Option(record.get(SOLUTION_SUBMISSION.ID)).map(v => SubmissionId(v.toLong))
      challengeId <- Option(record.get(CHALLENGE.ID)).map(v => ChallengeId(v.toLong))
      dojo        <- Option(record.get(CHALLENGE.DOJO)).flatMap(v => CodeDojo.fromCIString(CIString(v)))
      language    <- Option(record.get(CHALLENGE_LANGUAGE.LANGUAGE)).flatMap(v => Language.fromCIString(CIString(v)))
      difficulty <- Option(record.get(CHALLENGE.DIFFICULTY))
        .flatMap(v => ChallengeDifficulty.fromCIString(CIString(v)))
    } yield SubmissionLogEntry(
      id = id,
      challengeId = challengeId,
      dojo = dojo,
      challengeTitle = Option(record.get(CHALLENGE.TITLE)).getOrElse(""),
      solution = Option(record.get(SOLUTION.TITLE)).getOrElse(""),
      language = language,
      languageVersion = LanguageVersion.fromString(Option(record.get(CHALLENGE_LANGUAGE.LANGUAGEVERSION)).getOrElse("")),
      difficulty = difficulty,
      resultMessage = Option(record.get(SOLUTION_SUBMISSION.MESSAGE)).getOrElse(""),
      result = Option(record.get(SOLUTION_SUBMISSION.RESULT))
        .flatMap(v => SubmissionResult.fromCIString(CIString(v)))
        .getOrElse(SubmissionResult.Unknown),
      submissionDateTime = Option(record.get(SOLUTION_SUBMISSION.SUBMITDATETIME)),
      resultDateTime = Option(record.get(SOLUTION_SUBMISSION.RESULTDATETIME))
    )
}
