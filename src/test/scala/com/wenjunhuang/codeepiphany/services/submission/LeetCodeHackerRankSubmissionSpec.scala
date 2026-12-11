package com.wenjunhuang.codeepiphany.services.submission

import cats.effect.{ IO, Ref, Resource }
import cats.effect.testing.scalatest.AsyncIOSpec
import cats.syntax.all.*
import com.wenjunhuang.codeepiphany.PluginBundle
import com.wenjunhuang.codeepiphany.database.SqliteTestSupport
import com.wenjunhuang.codeepiphany.database.Tables.{
  CHALLENGE,
  CHALLENGE_LANGUAGE,
  HACKERRANK_CHALLENGE,
  HACKERRANK_SUBMISSION_CASE,
  LEETCODE_CHALLENGE,
  LEETCODE_SUBMISSION,
  SOLUTION,
  SOLUTION_SUBMISSION
}
import com.wenjunhuang.codeepiphany.database.tables.records.{
  HackerrankSubmissionCaseRecord,
  LeetcodeSubmissionRecord,
  SolutionSubmissionRecord
}
import com.wenjunhuang.codeepiphany.hackerrank.models.{
  HackerRankChallengeContent,
  HackerRankChallengeDetail,
  HackerRankChallengeDomain,
  HackerRankChallengeSearchByKeyWord,
  HackerRankChallengeSkill,
  HackerRankChallengeSubdomain,
  HackerRankContest,
  HackerRankRunCodeResponse,
  HackerRankSubmissionResponse,
  HackerRankUserInfo
}
import com.wenjunhuang.codeepiphany.hackerrank.services.{ HackerRankApi, HackerRankSubmissionAdapter }
import com.wenjunhuang.codeepiphany.leetcode.models.*
import com.wenjunhuang.codeepiphany.leetcode.models.runCode.LeetCodeRunResult
import com.wenjunhuang.codeepiphany.leetcode.models.submitAnswer.LeetCodeSubmitAnswerResult
import com.wenjunhuang.codeepiphany.leetcode.services.{ LeetCodeApi, LeetCodeSearchOrderBy, LeetCodeSubmissionAdapter }
import com.wenjunhuang.codeepiphany.model.{
  ChallengeDifficulty,
  ChallengeStatus,
  CodeDojo,
  Constants,
  Language,
  LanguageVersion,
  OrderDirection,
  SubmissionResult
}
import com.wenjunhuang.codeepiphany.model.newtypes.{ ChallengeId, ChallengeLanguageId, SolutionId, SubmissionId }
import com.wenjunhuang.codeepiphany.services.{
  AuthenticatedWebPreview,
  AuthenticatedWebPreviewOpener,
  BaseCodeEvaluationService,
  WebPreviewLauncher,
  WebPreviewRequest
}
import com.wenjunhuang.codeepiphany.services.http.CookieStore
import com.wenjunhuang.codeepiphany.settings.ChallengeSettings.{ ChallengeSettingsStateItem, TestCase }
import fs2.Stream
import io.circe.Json
import org.http4s.{ HttpRoutes, MediaType, ResponseCookie }
import org.http4s.circe.CirceEntityDecoder.*
import org.http4s.client.Client
import org.http4s.dsl.io.*
import org.http4s.headers.`Content-Type`
import org.jooq.DSLContext
import org.scalatest.OptionValues
import org.scalatest.freespec.AsyncFreeSpec
import org.scalatest.matchers.should.Matchers
import org.typelevel.ci.CIString

import java.net.HttpCookie
import java.time.LocalDateTime
import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*
import scala.jdk.OptionConverters.*

class LeetCodeHackerRankSubmissionSpec extends AsyncFreeSpec with AsyncIOSpec with Matchers with OptionValues {

  private val fixedNow = LocalDateTime.of(2026, 7, 1, 12, 0, 0)
  private val fastPoll = 1.millis

  private def okJson(body: String): IO[org.http4s.Response[IO]] =
    Ok(body).map(_.withContentType(`Content-Type`(MediaType.application.json)))

  private final class RecordingUiPort(
    consoleRef: Ref[IO, List[SubmissionConsoleMessage]],
    openedPreviewsRef: Ref[IO, List[AuthenticatedWebPreview]],
    previewOpener: AuthenticatedWebPreviewOpener
  ) extends SubmissionUiPort {
    override def reportSubmissionResult(message: SubmissionConsoleMessage): IO[Unit] =
      consoleRef.update(_ :+ message)

    override def openWebPreview(request: WebPreviewRequest): IO[Unit] =
      previewOpener.open(request).void

    override def requestBrowserVerification(request: BrowserVerificationRequest): IO[String] =
      IO.raiseError(new UnsupportedOperationException("Unexpected browser verification"))

    override def requestImageCaptcha(request: ImageCaptchaRequest): IO[String] =
      IO.raiseError(new UnsupportedOperationException("Unexpected image captcha"))

    def consoleMessages: IO[List[SubmissionConsoleMessage]] = consoleRef.get
    def openedPreviews: IO[List[AuthenticatedWebPreview]]   = openedPreviewsRef.get
  }

  private def makeUiPort(
    initialCookies: Map[CIString, List[HttpCookie]] = Map.empty
  ): IO[(RecordingUiPort, CookieStore)] =
    for {
      cookieStore <- CookieStore.inMemory(initialCookies)
      consoleRef  <- Ref.of[IO, List[SubmissionConsoleMessage]](Nil)
      previewsRef <- Ref.of[IO, List[AuthenticatedWebPreview]](Nil)
      launcher = new WebPreviewLauncher {
        override def open(preview: AuthenticatedWebPreview): IO[Unit] =
          previewsRef.update(_ :+ preview)
      }
      previewOpener = new AuthenticatedWebPreviewOpener(cookieStore, launcher)
    } yield (new RecordingUiPort(consoleRef, previewsRef, previewOpener), cookieStore)

  private def seedChallengeBase(
    dsl: DSLContext,
    challengeId: Long,
    challengeLanguageId: Long,
    solutionId: Long,
    dojo: CodeDojo,
    dojoId: String,
    slug: String,
    language: Language,
    languageVersion: LanguageVersion
  ): ChallengeSettingsStateItem = {
    dsl
      .newRecord(CHALLENGE)
      .setId(challengeId)
      .setTitle(s"Problem $slug")
      .setSlug(slug)
      .setDojo(dojo.value)
      .setDojoid(dojoId)
      .setDifficulty("Easy")
      .setDescription("desc")
      .store()

    dsl
      .newRecord(CHALLENGE_LANGUAGE)
      .setId(challengeLanguageId)
      .setChallengeid(challengeId)
      .setLanguage(language.value)
      .setLanguageversion(languageVersion.version)
      .setCodetemplate("")
      .store()

    dsl
      .newRecord(SOLUTION)
      .setId(solutionId)
      .setChallengeid(challengeId)
      .setCreatedatetime(fixedNow)
      .setTitle("Default")
      .setIsdefault(1)
      .store()

    ChallengeSettingsStateItem(
      challengeId = ChallengeId(challengeId),
      challengeLanguageId = ChallengeLanguageId(challengeLanguageId),
      codeDojo = dojo,
      language = language,
      solutionId = SolutionId(solutionId),
      testCases = Nil,
      defaultTestCases = Nil
    )
  }

  private def seedLeetCodeChallenge(
    dsl: DSLContext,
    dojo: LeetCodeDojo,
    challengeId: Long = 100L,
    questionId: String = "1",
    slug: String = "two-sum",
    language: Language = Language.Python,
    languageVersion: LanguageVersion = LanguageVersion.SpecificVersion("3")
  ): ChallengeSettingsStateItem = {
    val item = seedChallengeBase(
      dsl = dsl,
      challengeId = challengeId,
      challengeLanguageId = challengeId + 1,
      solutionId = challengeId + 2,
      dojo = dojo,
      dojoId = questionId,
      slug = slug,
      language = language,
      languageVersion = languageVersion
    )
    dsl
      .newRecord(LEETCODE_CHALLENGE)
      .setId(challengeId)
      .setFrontendquestionid(questionId)
      .setTestcase("[2,7,11,15]\n9")
      .store()
    item
  }

  private def seedHackerRankChallenge(
    dsl: DSLContext,
    challengeId: Long = 200L,
    dojoId: String = "23074",
    slug: String = "birthday-cake-candles",
    contest: HackerRankContest = HackerRankContest.Master,
    language: Language = Language.Python,
    languageVersion: LanguageVersion = LanguageVersion.SpecificVersion("3")
  ): ChallengeSettingsStateItem = {
    val item = seedChallengeBase(
      dsl = dsl,
      challengeId = challengeId,
      challengeLanguageId = challengeId + 1,
      solutionId = challengeId + 2,
      dojo = CodeDojo.HackerRank,
      dojoId = dojoId,
      slug = slug,
      language = language,
      languageVersion = languageVersion
    )
    dsl
      .newRecord(HACKERRANK_CHALLENGE)
      .setId(challengeId)
      .setContestslug(contest.slug)
      .setContest(contest.slug)
      .store()
    item
  }

  private def findSubmission(dsl: DSLContext, submissionId: SubmissionId): Option[SolutionSubmissionRecord] =
    dsl
      .selectFrom(SOLUTION_SUBMISSION)
      .where(SOLUTION_SUBMISSION.ID.eq(submissionId.value))
      .fetchOptional()
      .toScala

  private def findAllSubmissions(dsl: DSLContext): List[SolutionSubmissionRecord] =
    dsl.selectFrom(SOLUTION_SUBMISSION).fetch().asScala.toList

  private def findLeetCodeSubmission(dsl: DSLContext, submissionId: SubmissionId): Option[LeetcodeSubmissionRecord] =
    dsl
      .selectFrom(LEETCODE_SUBMISSION)
      .where(LEETCODE_SUBMISSION.ID.eq(submissionId.value))
      .fetchOptional()
      .toScala

  private def findHackerRankCases(
    dsl: DSLContext,
    submissionId: SubmissionId
  ): List[HackerrankSubmissionCaseRecord] =
    dsl
      .selectFrom(HACKERRANK_SUBMISSION_CASE)
      .where(HACKERRANK_SUBMISSION_CASE.SUBMISSIONID.eq(submissionId.value))
      .orderBy(HACKERRANK_SUBMISSION_CASE.NUM.asc())
      .fetch()
      .asScala
      .toList

  private def pythonWithRegion(innerBody: String): String =
    s"""# local helper
       |# ${Constants.SUBMIT_CODE_REGION_BEGIN}
       |$innerBody
       |# ${Constants.SUBMIT_CODE_REGION_END}
       |# local footer
       |""".stripMargin

  private abstract class StubLeetCodeApi extends LeetCodeApi {
    override def getCSRFToken: IO[String]                                = IO.pure("csrf")
    override def getFavoriteList: IO[List[LeetCodeFavoriteItem]]         = IO.pure(Nil)
    override def getCategoryList: IO[List[LeetCodeCategoryListItem]]     = IO.pure(Nil)
    override def getTagTypeWithTags: IO[List[LeetCodeTagTypeWithTags]]   = IO.pure(Nil)
    override def getCompanyTags: IO[List[LeetCodeProblemsetCompanyTag]]  = IO.pure(Nil)
    override def getQuestionCompanyTags: IO[List[LeetCodeQuestionCompanyTag]] = IO.pure(Nil)
    override def getPositionTags: IO[List[LeetCodeProblemsetPositionTag]]     = IO.pure(Nil)
    override def searchChallenges(
      offset: Int,
      limit: Int,
      category: Option[LeetCodeCategoryListItem],
      favorite: Option[LeetCodeFavoriteItem],
      difficulty: Option[ChallengeDifficulty],
      status: Option[ChallengeStatus],
      tags: List[LeetCodeTag],
      orderBy: Option[(LeetCodeSearchOrderBy, OrderDirection)]
    ): IO[LeetCodeChallengeList] = IO.raiseError(new UnsupportedOperationException)
    override def searchChallengesWithKeyword(
      offset: Int,
      limit: Int,
      keyword: String,
      orderBy: Option[(LeetCodeSearchOrderBy, OrderDirection)]
    ): IO[LeetCodeChallengeList] = IO.raiseError(new UnsupportedOperationException)
    override def searchCompanyChallenges(
      offset: Int,
      limit: Int,
      interviewPeriodSlug: Option[String],
      companySlugs: List[String],
      positionSlugs: List[String],
      difficulty: Option[ChallengeDifficulty],
      status: Option[ChallengeStatus],
      tags: List[LeetCodeTag],
      orderBy: Option[(LeetCodeSearchOrderBy, OrderDirection)]
    ): IO[LeetCodeCompanyChallengeList] = IO.raiseError(new UnsupportedOperationException)
    override def getUserInfo: IO[LeetCodeUserInfo]                        = IO.raiseError(new UnsupportedOperationException)
    override def checkLogin(): IO[Boolean]                                = IO.pure(true)
    override def getQuestionData(slug: String): IO[LeetCodeChallengeData] = IO.raiseError(new UnsupportedOperationException)
    override def runAnswer(
      id: String,
      slug: String,
      testCase: String,
      language: Language,
      languageVersion: LanguageVersion,
      code: String
    ): Stream[IO, LeetCodeRunResult] = Stream.empty
    override def submitContestAnswer(
      id: String,
      slug: String,
      contestSlug: String,
      language: Language,
      languageVersion: LanguageVersion,
      code: String
    ): Stream[IO, LeetCodeSubmitAnswerResult] = Stream.empty
    override def getSolutionTags(questionSlug: String): IO[LeetCodeSolutionTags] =
      IO.raiseError(new UnsupportedOperationException)
    override def searchQuestionSolutionArticles(
      offset: Int,
      limit: Int,
      questionSlug: String,
      orderBy: LeetCodeQuestionSolutionArticlesOrderBy,
      userInput: Option[String],
      tagSlugs: List[String]
    ): IO[LeetCodeQuestionSolutionArticles] = IO.raiseError(new UnsupportedOperationException)
    override def getSolutionArticle(articleSlug: String): IO[LeetCodeSolutionArticle] =
      IO.raiseError(new UnsupportedOperationException)
  }

  private abstract class StubHackerRankApi extends HackerRankApi {
    override def getInitialData: IO[(HackerRankUserInfo, List[HackerRankChallengeDomain])] =
      IO.raiseError(new UnsupportedOperationException)
    override def getChallengeContent(challengeSlug: String, contest: HackerRankContest): IO[HackerRankChallengeContent] =
      IO.raiseError(new UnsupportedOperationException)
    override def getChallengeDetail(challengeSlug: String, contest: HackerRankContest): IO[HackerRankChallengeDetail] =
      IO.raiseError(new UnsupportedOperationException)
    override def searchChallenges(
      offset: Int,
      limit: Int,
      contest: HackerRankContest,
      domainSlug: String,
      status: List[ChallengeStatus],
      skills: List[HackerRankChallengeSkill],
      difficulties: List[ChallengeDifficulty],
      subdomains: List[HackerRankChallengeSubdomain]
    ): IO[(Int, List[HackerRankChallengeDetail])] = IO.pure((0, Nil))
    override def searchChallengesWithKeyword(
      contest: HackerRankContest,
      keyword: String
    ): IO[List[(HackerRankContest, HackerRankChallengeSearchByKeyWord)]] = IO.pure(Nil)
    override def checkLogin(): IO[Boolean] = IO.pure(true)
    override def runAnswer(
      challengeSlug: String,
      contest: HackerRankContest,
      language: Language,
      langVer: LanguageVersion,
      code: String
    ): Stream[IO, HackerRankRunCodeResponse] = Stream.empty
  }

  private def sampleLeetCodeSuccess(
    submissionId: String = "987654",
    statusMsg: String = "Accepted",
    statusRuntime: String = "36 ms",
    statusMemory: String = "17.5 MB",
    memory: Int = 17500000,
    runtimePercentile: Option[Float] = Some(92.5f),
    memoryPercentile: Option[Float] = Some(84.25f),
    totalCorrect: Option[Int] = Some(63),
    totalTestcases: Option[Int] = Some(63),
    input: Option[String] = None,
    inputFormatted: Option[String] = None,
    lastTestcase: Option[String] = None,
    codeOutput: Option[String] = None,
    expectedOutput: Option[String] = None,
    stdOutput: Option[String] = None,
    compileError: Option[String] = None,
    fullCompileError: Option[String] = None,
    runtimeError: Option[String] = None,
    fullRuntimeError: Option[String] = None
  ): LeetCodeSubmitAnswerResult.Success =
    LeetCodeSubmitAnswerResult.Success(
      statusCode = if statusMsg == "Accepted" then 10 else 11,
      lang = "python3",
      runSuccess = statusMsg == "Accepted" || statusMsg == "Wrong Answer",
      compileError = compileError,
      fullCompileError = fullCompileError,
      runtimeError = runtimeError,
      fullRuntimeError = fullRuntimeError,
      statusRuntime = statusRuntime,
      memory = memory,
      questionId = "1",
      codeOutput = codeOutput,
      stdOutput = stdOutput,
      lastTestcase = lastTestcase,
      expectedOutput = expectedOutput,
      taskFinishTime = 1713614450000L,
      taskName = "judger.judgetask.Judge",
      finished = true,
      statusMsg = statusMsg,
      state = "SUCCESS",
      totalCorrect = totalCorrect,
      totalTestcases = totalTestcases,
      submissionId = submissionId,
      runtimePercentile = runtimePercentile,
      statusMemory = statusMemory,
      memoryPercentile = memoryPercentile,
      prettyLang = "Python3",
      inputFormatted = inputFormatted,
      input = input
    )

  "LeetCode and LeetCodeCN submission pipeline" - {

    "runs LeetCode submission end-to-end with fixture http4s client, extracts code region, persists LEETCODE_SUBMISSION atomically, and reports console + preview" in {
      SqliteTestSupport.withMigratedDatabase { dsl =>
        val item    = seedLeetCodeChallenge(dsl, CodeDojo.LeetCode, questionId = "1", slug = "two-sum")
        val rawCode = pythonWithRegion("class Solution:\n    def twoSum(self, nums, target): return [0, 1]")

        for {
          submittedJsonRef <- Ref.of[IO, Option[Json]](None)
          pollCountRef     <- Ref.of[IO, Int](0)
          routes = HttpRoutes.of[IO] {
            case GET -> Root / "api" / "home" / "" =>
              Ok("ok").map(_.addCookie(ResponseCookie("csrftoken", "lc-csrf-1")))
            case req @ POST -> Root / "problems" / "two-sum" / "submit" / "" =>
              req.as[Json].flatMap { body =>
                submittedJsonRef.set(Some(body)) *> okJson("""{"submission_id": 987654}""")
              }
            case GET -> Root / "submissions" / "detail" / "987654" / "check" / "" =>
              pollCountRef.modify(n => (n + 1, n + 1)).flatMap {
                case 1 => okJson("""{"state":"STARTED"}""")
                case 2 => okJson("""{"state":"PENDING"}""")
                case _ =>
                  okJson(
                    """{
                      |  "status_code": 10,
                      |  "lang": "python3",
                      |  "run_success": true,
                      |  "status_runtime": "36 ms",
                      |  "memory": 17500000,
                      |  "question_id": "1",
                      |  "task_finish_time": 1713614450000,
                      |  "task_name": "judger.judgetask.Judge",
                      |  "finished": true,
                      |  "status_msg": "Accepted",
                      |  "state": "SUCCESS",
                      |  "total_correct": 63,
                      |  "total_testcases": 63,
                      |  "submission_id": "987654",
                      |  "runtime_percentile": 92.5,
                      |  "status_memory": "17.5 MB",
                      |  "memory_percentile": 84.25,
                      |  "pretty_lang": "Python3"
                      |}""".stripMargin
                  )
              }
          }
          (uiPort, cookieStore) <- makeUiPort(
            initialCookies = Map(
              CodeDojo.LeetCode.domain   -> List(new HttpCookie("LEETCODE_SESSION", "lc-com-session")),
              CodeDojo.LeetCodeCN.domain -> List(new HttpCookie("LEETCODE_SESSION", "lc-cn-session"))
            )
          )
          api      = LeetCodeApi(CodeDojo.LeetCode, Client.fromHttpApp(routes.orNotFound), cookieStore, fastPoll)
          pipeline = new SubmissionPipeline(Resource.pure(dsl), uiPort, () => fixedNow)
          result  <- pipeline.submit(new LeetCodeSubmissionAdapter(CodeDojo.LeetCode, api), item, IO.pure(rawCode))
          sent    <- submittedJsonRef.get
          console <- uiPort.consoleMessages
          _       <- uiPort.openWebPreview(console.head.detailPreview.value)
          opens   <- uiPort.openedPreviews
        } yield {
          val expectedCode = SubmissionCodeLoader.extractCode(CodeDojo.LeetCode, Language.Python, rawCode)
          sent.value.hcursor.get[String]("typed_code") shouldBe Right(expectedCode)
          sent.value.hcursor.get[String]("question_id") shouldBe Right("1")
          sent.value.hcursor.get[String]("lang") shouldBe Right("python3")

          val baseRow = findSubmission(dsl, result.submissionId).value
          baseRow.getResult shouldBe SubmissionResult.Success.value
          baseRow.getDojosubmissionid shouldBe "987654"
          baseRow.getLocalcode shouldBe rawCode
          baseRow.getSubmitcode shouldBe expectedCode
          baseRow.getSubmitdatetime shouldBe fixedNow
          baseRow.getMessage should include("36 ms")
          baseRow.getMessage should include("92.50%")
          baseRow.getMessage should include("17.5 MB")
          baseRow.getMessage should include("84.25%")

          val lcRow = findLeetCodeSubmission(dsl, result.submissionId).value
          lcRow.getId shouldBe result.submissionId.value
          lcRow.getStatusruntime shouldBe "36 ms"
          lcRow.getStatusmemory shouldBe "17.5 MB"
          lcRow.getMemory shouldBe 17500000
          lcRow.getRuntimepercentile.floatValue() shouldBe 92.5f
          lcRow.getMemorypercentile.floatValue() shouldBe 84.25f
          lcRow.getTotalcorrect shouldBe 63
          lcRow.getTotaltestcases shouldBe 63

          console should have size 1
          console.head.level shouldBe ConsoleReportLevel.Info
          console.head.dojo shouldBe CodeDojo.LeetCode
          console.head.text should include(PluginBundle.message("submission.passed"))
          console.head.text should include("36 ms")
          console.head.detailLinkLabel.value shouldBe PluginBundle.message("submissionResult.viewDetails")
          console.head.detailPreview.value shouldBe WebPreviewRequest(
            url = "https://leetcode.com/problems/two-sum/submissions/987654/",
            host = CodeDojo.LeetCode.domain,
            title = "987654"
          )

          opens should have size 1
          opens.head.domain shouldBe "leetcode.com"
          opens.head.cookies.map(c => (c.getName, c.getValue)) should contain(("LEETCODE_SESSION", "lc-com-session"))
          opens.head.cookies.map(_.getValue) should not contain "lc-cn-session"
        }
      }
    }

    "runs LeetCodeCN submission end-to-end with leetcode.cn detail URL/cookies and rejects mismatched LeetCode item" in {
      SqliteTestSupport.withMigratedDatabase { dsl =>
        val cnItem = seedLeetCodeChallenge(dsl, CodeDojo.LeetCodeCN, challengeId = 110L, questionId = "2", slug = "add-two-numbers")
        val lcItem = seedLeetCodeChallenge(dsl, CodeDojo.LeetCode, challengeId = 120L, questionId = "1", slug = "two-sum")

        for {
          pollCountRef <- Ref.of[IO, Int](0)
          routes = HttpRoutes.of[IO] {
            case GET -> Root / "api" / "home" / "" =>
              Ok("ok").map(_.addCookie(ResponseCookie("csrftoken", "cn-csrf")))
            case POST -> Root / "problems" / "add-two-numbers" / "submit" / "" =>
              okJson("""{"submission_id": 654321}""")
            case GET -> Root / "submissions" / "detail" / "654321" / "check" / "" =>
              pollCountRef.modify(n => (n + 1, n + 1)).flatMap {
                case 1 => okJson("""{"state":"PENDING"}""")
                case _ =>
                  okJson(
                    """{
                      |  "status_code": 10,
                      |  "lang": "python3",
                      |  "run_success": true,
                      |  "status_runtime": "12 ms",
                      |  "memory": 16200000,
                      |  "question_id": "2",
                      |  "task_finish_time": 1713614500000,
                      |  "task_name": "judger.judgetask.Judge",
                      |  "finished": true,
                      |  "status_msg": "Accepted",
                      |  "state": "SUCCESS",
                      |  "total_correct": 1568,
                      |  "total_testcases": 1568,
                      |  "submission_id": "654321",
                      |  "runtime_percentile": 98.1,
                      |  "status_memory": "16.2 MB",
                      |  "memory_percentile": 77.5,
                      |  "pretty_lang": "Python3"
                      |}""".stripMargin
                  )
              }
          }
          (uiPort, cookieStore) <- makeUiPort(
            initialCookies = Map(
              CodeDojo.LeetCode.domain   -> List(new HttpCookie("LEETCODE_SESSION", "lc-com-session")),
              CodeDojo.LeetCodeCN.domain -> List(new HttpCookie("LEETCODE_SESSION", "lc-cn-session"))
            )
          )
          api       = LeetCodeApi(CodeDojo.LeetCodeCN, Client.fromHttpApp(routes.orNotFound), cookieStore, fastPoll)
          adapter   = new LeetCodeSubmissionAdapter(CodeDojo.LeetCodeCN, api)
          pipeline  = new SubmissionPipeline(Resource.pure(dsl), uiPort, () => fixedNow)
          mismatch <- pipeline.submit(adapter, lcItem, IO.pure(pythonWithRegion("pass"))).attempt
          result   <- pipeline.submit(adapter, cnItem, IO.pure(pythonWithRegion("pass")))
          console  <- uiPort.consoleMessages
          _        <- uiPort.openWebPreview(console.head.detailPreview.value)
          opens    <- uiPort.openedPreviews
        } yield {
          mismatch.left.toOption.value shouldBe a[IllegalAccessException]
          findAllSubmissions(dsl) should have size 1

          val baseRow = findSubmission(dsl, result.submissionId).value
          baseRow.getResult shouldBe SubmissionResult.Success.value
          baseRow.getDojosubmissionid shouldBe "654321"

          val cnRow = findLeetCodeSubmission(dsl, result.submissionId).value
          cnRow.getTotalcorrect shouldBe 1568
          cnRow.getTotaltestcases shouldBe 1568

          console should have size 1
          console.head.dojo shouldBe CodeDojo.LeetCodeCN
          console.head.detailPreview.value shouldBe WebPreviewRequest(
            url = "https://leetcode.cn/problems/add-two-numbers/submissions/654321/",
            host = CodeDojo.LeetCodeCN.domain,
            title = "654321"
          )

          opens should have size 1
          opens.head.domain shouldBe "leetcode.cn"
          opens.head.cookies.map(c => (c.getName, c.getValue)) should contain(("LEETCODE_SESSION", "lc-cn-session"))
          opens.head.cookies.map(_.getValue) should not contain "lc-com-session"
        }
      }
    }

    "persists Wrong Answer, CompilationError, RuntimeError, and Timeout diagnostics in LEETCODE_SUBMISSION and reports ConsoleReportLevel.Error" in {
      SqliteTestSupport.withMigratedDatabase { dsl =>
        val item = seedLeetCodeChallenge(dsl, CodeDojo.LeetCode, questionId = "1", slug = "two-sum")

        def runWithResult(resp: LeetCodeSubmitAnswerResult.Success) =
          for {
            (uiPort, _) <- makeUiPort()
            api = new StubLeetCodeApi {
              override def submitAnswer(
                id: String,
                slug: String,
                language: Language,
                languageVersion: LanguageVersion,
                code: String
              ): Stream[IO, LeetCodeSubmitAnswerResult] =
                Stream.emits(
                  List(
                    LeetCodeSubmitAnswerResult.Started(resp.submissionId, "STARTED"),
                    resp
                  )
                )
            }
            pipeline = new SubmissionPipeline(Resource.pure(dsl), uiPort, () => fixedNow)
            res     <- pipeline.submit(new LeetCodeSubmissionAdapter(CodeDojo.LeetCode, api), item, IO.pure(pythonWithRegion("pass")))
            msgs    <- uiPort.consoleMessages
          } yield (res, msgs)

        for {
          (waRes, waMsgs) <- runWithResult(
            sampleLeetCodeSuccess(
              submissionId = "1001",
              statusMsg = "Wrong Answer",
              statusRuntime = "N/A",
              statusMemory = "N/A",
              memory = 0,
              runtimePercentile = None,
              memoryPercentile = None,
              totalCorrect = Some(12),
              totalTestcases = Some(63),
              input = Some("[2,7,11,15]\n9"),
              inputFormatted = Some("[2,7,11,15], 9"),
              lastTestcase = Some("[2,7,11,15]\n9"),
              codeOutput = Some("[1,0]"),
              expectedOutput = Some("[0,1]"),
              stdOutput = Some("debug log")
            )
          )
          (ceRes, ceMsgs) <- runWithResult(
            sampleLeetCodeSuccess(
              submissionId = "1002",
              statusMsg = "Compile Error",
              statusRuntime = "N/A",
              statusMemory = "N/A",
              memory = 0,
              runtimePercentile = None,
              memoryPercentile = None,
              totalCorrect = None,
              totalTestcases = None,
              compileError = Some("short error"),
              fullCompileError = Some("Line 3: SyntaxError: invalid syntax")
            )
          )
          (reRes, reMsgs) <- runWithResult(
            sampleLeetCodeSuccess(
              submissionId = "1003",
              statusMsg = "Runtime Error",
              statusRuntime = "N/A",
              statusMemory = "N/A",
              memory = 0,
              runtimePercentile = None,
              memoryPercentile = None,
              totalCorrect = Some(5),
              totalTestcases = Some(63),
              runtimeError = Some("ZeroDivisionError"),
              fullRuntimeError = Some("Traceback: ZeroDivisionError: division by zero")
            )
          )
          (tleRes, tleMsgs) <- runWithResult(
            sampleLeetCodeSuccess(
              submissionId = "1004",
              statusMsg = "Time Limit Exceeded",
              statusRuntime = "N/A",
              statusMemory = "N/A",
              memory = 0,
              runtimePercentile = None,
              memoryPercentile = None,
              totalCorrect = Some(50),
              totalTestcases = Some(63)
            )
          )
        } yield {
          // Wrong Answer
          val waBase = findSubmission(dsl, waRes.submissionId).value
          waBase.getResult shouldBe SubmissionResult.Failure.value
          waBase.getMessage should include("[2,7,11,15]\n9")
          waBase.getMessage should include("[1,0]")
          waBase.getMessage should include("[0,1]")
          val waExtra = findLeetCodeSubmission(dsl, waRes.submissionId).value
          waExtra.getInputformatted shouldBe "[2,7,11,15], 9"
          waExtra.getLasttestcase shouldBe "[2,7,11,15]\n9"
          waExtra.getCodeoutput shouldBe "[1,0]"
          waExtra.getExpectedoutput shouldBe "[0,1]"
          waExtra.getStdoutput shouldBe "debug log"
          waExtra.getRuntimepercentile shouldBe null
          waExtra.getMemorypercentile shouldBe null
          waExtra.getTotalcorrect shouldBe 12
          waExtra.getTotaltestcases shouldBe 63
          waMsgs.head.level shouldBe ConsoleReportLevel.Error
          waMsgs.head.text should include(SubmissionResult.Failure.show)

          // Compile Error prefers fullCompileError
          val ceBase = findSubmission(dsl, ceRes.submissionId).value
          ceBase.getResult shouldBe SubmissionResult.CompilationError.value
          ceBase.getMessage shouldBe "Line 3: SyntaxError: invalid syntax"
          ceMsgs.head.level shouldBe ConsoleReportLevel.Error
          ceMsgs.head.text should include("Line 3: SyntaxError: invalid syntax")

          // Runtime Error prefers fullRuntimeError
          val reBase = findSubmission(dsl, reRes.submissionId).value
          reBase.getResult shouldBe SubmissionResult.RuntimeError.value
          reBase.getMessage shouldBe "Traceback: ZeroDivisionError: division by zero"
          reMsgs.head.level shouldBe ConsoleReportLevel.Error

          // Time Limit Exceeded
          val tleBase = findSubmission(dsl, tleRes.submissionId).value
          tleBase.getResult shouldBe SubmissionResult.Timeout.value
          tleBase.getMessage shouldBe "Time Limit Exceeded"
          tleMsgs.head.level shouldBe ConsoleReportLevel.Error
        }
      }
    }

    "transitions LeetCode submission to Unknown on mid-flight error with zero LEETCODE_SUBMISSION rows and rejects missing challenge metadata" in {
      SqliteTestSupport.withMigratedDatabase { dsl =>
        val item = seedLeetCodeChallenge(dsl, CodeDojo.LeetCode)
        val missingItem = ChallengeSettingsStateItem(
          challengeId = ChallengeId(999L),
          challengeLanguageId = ChallengeLanguageId(999L),
          codeDojo = CodeDojo.LeetCode,
          language = Language.Python,
          solutionId = SolutionId(999L),
          testCases = Nil,
          defaultTestCases = Nil
        )

        for {
          observedBeforeErrorRef <- Ref.of[IO, Option[(String, String, Int)]](None)
          (uiPort, _)            <- makeUiPort()
          api = new StubLeetCodeApi {
            override def submitAnswer(
              id: String,
              slug: String,
              language: Language,
              languageVersion: LanguageVersion,
              code: String
            ): Stream[IO, LeetCodeSubmitAnswerResult] =
              Stream.emit(LeetCodeSubmitAnswerResult.Started("777888", "STARTED")) ++
                Stream.eval {
                  IO.delay {
                    val row     = findAllSubmissions(dsl).head
                    val lcCount = dsl.selectCount().from(LEETCODE_SUBMISSION).fetchOne(0, classOf[Int])
                    (row.getResult, row.getDojosubmissionid, lcCount)
                  }.flatMap(s => observedBeforeErrorRef.set(Some(s))) *>
                    IO.raiseError[LeetCodeSubmitAnswerResult](new RuntimeException("LeetCode check endpoint 503"))
                }
          }
          pipeline    = new SubmissionPipeline(Resource.pure(dsl), uiPort, () => fixedNow)
          adapter     = new LeetCodeSubmissionAdapter(CodeDojo.LeetCode, api)
          missingErr <- pipeline.submit(adapter, missingItem, IO.pure(pythonWithRegion("pass"))).attempt
          streamErr  <- pipeline.submit(adapter, item, IO.pure(pythonWithRegion("pass"))).attempt
          beforeErr  <- observedBeforeErrorRef.get
          console    <- uiPort.consoleMessages
        } yield {
          missingErr.left.toOption.value shouldBe a[IllegalStateException]
          streamErr.left.toOption.value.getMessage shouldBe "LeetCode check endpoint 503"

          // After Started event, row was Processing with dojoSubmissionId=777888 and 0 LEETCODE_SUBMISSION rows
          beforeErr.value shouldBe (SubmissionResult.Processing.value, "777888", 0)

          // After mid-flight failure, row transitioned to Unknown and no extra rows exist
          val rows = findAllSubmissions(dsl)
          rows should have size 1
          rows.head.getResult shouldBe SubmissionResult.Unknown.value
          rows.head.getMessage shouldBe "LeetCode check endpoint 503"
          rows.head.getDojosubmissionid shouldBe "777888"
          dsl.selectCount().from(LEETCODE_SUBMISSION).fetchOne(0, classOf[Int]) shouldBe 0
          console shouldBe empty
        }
      }
    }
  }

  "HackerRank submission pipeline" - {

    "runs Master contest submission end-to-end with fixture http4s client, replaces HACKERRANK_SUBMISSION_CASE atomically across polls, and builds non-contest detail URL" in {
      SqliteTestSupport.withMigratedDatabase { dsl =>
        val item    = seedHackerRankChallenge(dsl, slug = "birthday-cake-candles", contest = HackerRankContest.Master)
        val rawCode = pythonWithRegion("print(2)")

        for {
          submittedJsonRef <- Ref.of[IO, Option[Json]](None)
          pollCountRef     <- Ref.of[IO, Int](0)
          routes = HttpRoutes.of[IO] {
            case GET -> Root / "challenges" / "birthday-cake-candles" / "problem" =>
              Ok("""<html><head><meta id="csrf-token" content="hr-csrf-master" /></head><body>ok</body></html>""")
                .map(_.addCookie(ResponseCookie("_hrank_session", "hr-sess-master")))
            case req @ POST -> Root / "rest" / "contests" / "master" / "challenges" / "birthday-cake-candles" / "submissions" =>
              req.as[Json].flatMap { body =>
                submittedJsonRef.set(Some(body)) *> okJson("""{"model":{"id":555000111}}""")
              }
            case GET -> Root / "rest" / "contests" / "master" / "challenges" / "birthday-cake-candles" / "submissions" / "555000111" =>
              pollCountRef.modify(n => (n + 1, n + 1)).flatMap {
                case 1 =>
                  okJson(
                    """{
                      |  "model": {
                      |    "id": 555000111,
                      |    "challenge_id": 23074,
                      |    "status": "Processing",
                      |    "score_processed": 0,
                      |    "solved": 0,
                      |    "partial": 0,
                      |    "compile_status": null,
                      |    "compile_message": null,
                      |    "testcase_status": [],
                      |    "testcase_message": [],
                      |    "codechecker_signal": [],
                      |    "codechecker_time": [],
                      |    "stderr": null
                      |  }
                      |}""".stripMargin
                  )
                case 2 =>
                  okJson(
                    """{
                      |  "model": {
                      |    "id": 555000111,
                      |    "challenge_id": 23074,
                      |    "status": "Processing",
                      |    "score_processed": 1,
                      |    "solved": 0,
                      |    "partial": 1,
                      |    "compile_status": 0,
                      |    "compile_message": "",
                      |    "testcase_status": [1],
                      |    "testcase_message": ["Success"],
                      |    "codechecker_signal": [0],
                      |    "codechecker_time": [0.04],
                      |    "stderr": null
                      |  }
                      |}""".stripMargin
                  )
                case _ =>
                  okJson(
                    """{
                      |  "model": {
                      |    "id": 555000111,
                      |    "challenge_id": 23074,
                      |    "status": "Accepted",
                      |    "score_processed": 3,
                      |    "solved": 1,
                      |    "partial": 0,
                      |    "compile_status": 0,
                      |    "compile_message": "",
                      |    "testcase_status": [1, 1, 1],
                      |    "testcase_message": ["Success", "Success", "Success"],
                      |    "codechecker_signal": [0, 0, 0],
                      |    "codechecker_time": [0.04, 0.05, 0.07],
                      |    "stderr": null
                      |  }
                      |}""".stripMargin
                  )
              }
          }
          (uiPort, cookieStore) <- makeUiPort(
            initialCookies = Map(
              CodeDojo.HackerRank.domain -> List(new HttpCookie("remember_hacker_token", "hr-token-1")),
              CodeDojo.LeetCode.domain   -> List(new HttpCookie("LEETCODE_SESSION", "other-session"))
            )
          )
          api      = HackerRankApi(Client.fromHttpApp(routes.orNotFound), cookieStore, fastPoll)
          pipeline = new SubmissionPipeline(Resource.pure(dsl), uiPort, () => fixedNow)
          result  <- pipeline.submit(new HackerRankSubmissionAdapter(api), item, IO.pure(rawCode))
          sent    <- submittedJsonRef.get
          console <- uiPort.consoleMessages
          _       <- uiPort.openWebPreview(console.head.detailPreview.value)
          opens   <- uiPort.openedPreviews
        } yield {
          val expectedCode = SubmissionCodeLoader.extractCode(CodeDojo.HackerRank, Language.Python, rawCode)
          sent.value.hcursor.get[String]("code") shouldBe Right(expectedCode)
          sent.value.hcursor.get[String]("contest_slug") shouldBe Right("master")
          sent.value.hcursor.get[String]("challenge_slug") shouldBe Right("birthday-cake-candles")
          sent.value.hcursor.get[String]("language") shouldBe Right("python3")

          val baseRow = findSubmission(dsl, result.submissionId).value
          baseRow.getResult shouldBe SubmissionResult.Success.value
          baseRow.getMessage shouldBe "Accepted"
          baseRow.getDojosubmissionid shouldBe "555000111"
          baseRow.getLocalcode shouldBe rawCode
          baseRow.getSubmitcode shouldBe expectedCode

          // Previous intermediate case rows were cleanly replaced — exactly 3 rows indexed 0..2
          val cases = findHackerRankCases(dsl, result.submissionId)
          cases.map(c => (c.getNum.intValue(), c.getTestcasestatus.intValue(), c.getTestcasemessage, c.getCodecheckersignal.intValue())) shouldBe List(
            (0, 1, "Success", 0),
            (1, 1, "Success", 0),
            (2, 1, "Success", 0)
          )
          cases.map(_.getCodecheckertime.floatValue()) shouldBe List(0.04f, 0.05f, 0.07f)

          console should have size 1
          console.head.level shouldBe ConsoleReportLevel.Info
          console.head.dojo shouldBe CodeDojo.HackerRank
          console.head.text should include(PluginBundle.message("submission.passed"))
          console.head.detailLinkLabel.value shouldBe PluginBundle.message("submissionResult.viewDetails")
          console.head.detailPreview.value shouldBe WebPreviewRequest(
            url = "https://hackerrank.com/challenges/birthday-cake-candles/submissions/code/555000111",
            host = CodeDojo.HackerRank.domain,
            title = "555000111"
          )

          opens should have size 1
          opens.head.domain shouldBe "hackerrank.com"
          opens.head.cookies.map(c => (c.getName, c.getValue)) should contain(("remember_hacker_token", "hr-token-1"))
          opens.head.cookies.map(c => (c.getName, c.getValue)) should contain(("_hrank_session", "hr-sess-master"))
          opens.head.cookies.map(_.getValue) should not contain "other-session"
        }
      }
    }

    "runs ProjectEuler contest submission with contest-scoped detail URL and persists mixed Wrong Answer test cases" in {
      SqliteTestSupport.withMigratedDatabase { dsl =>
        val item = seedHackerRankChallenge(
          dsl,
          challengeId = 210L,
          dojoId = "4001",
          slug = "euler001",
          contest = HackerRankContest.ProjectEuler
        )

        for {
          (uiPort, _) <- makeUiPort()
          api = new StubHackerRankApi {
            override def submitAnswer(
              challengeSlug: String,
              contest: HackerRankContest,
              language: Language,
              langVer: LanguageVersion,
              code: String
            ): Stream[IO, HackerRankSubmissionResponse] = {
              contest shouldBe HackerRankContest.ProjectEuler
              Stream.emits(
                List(
                  HackerRankSubmissionResponse(
                    id = 9000001234L,
                    challengeId = 4001L,
                    status = "Processing",
                    scoreProcessed = 1,
                    solved = 0,
                    partial = 1,
                    compileStatus = Some(0),
                    compileMessage = Some(""),
                    testcaseStatus = List(1),
                    testcaseMessage = List("Success"),
                    codecheckerSignal = List(0),
                    codecheckerTime = List(BigDecimal("0.05")),
                    stderr = None
                  ),
                  HackerRankSubmissionResponse(
                    id = 9000001234L,
                    challengeId = 4001L,
                    status = "Wrong Answer",
                    scoreProcessed = 3,
                    solved = 0,
                    partial = 1,
                    compileStatus = Some(0),
                    compileMessage = Some(""),
                    testcaseStatus = List(1, 0),
                    testcaseMessage = List("Success", "Wrong Answer"),
                    codecheckerSignal = List(0, 0),
                    codecheckerTime = List(BigDecimal("0.05"), BigDecimal("0.11")),
                    stderr = None
                  )
                )
              )
            }
          }
          pipeline = new SubmissionPipeline(Resource.pure(dsl), uiPort, () => fixedNow)
          result  <- pipeline.submit(new HackerRankSubmissionAdapter(api), item, IO.pure(pythonWithRegion("print(0)")))
          console <- uiPort.consoleMessages
        } yield {
          val baseRow = findSubmission(dsl, result.submissionId).value
          baseRow.getResult shouldBe SubmissionResult.Failure.value
          baseRow.getMessage shouldBe "Wrong Answer"
          baseRow.getDojosubmissionid shouldBe "9000001234"

          val cases = findHackerRankCases(dsl, result.submissionId)
          cases.map(c => (c.getNum.intValue(), c.getTestcasestatus.intValue(), c.getTestcasemessage)) shouldBe List(
            (0, 1, "Success"),
            (1, 0, "Wrong Answer")
          )

          console should have size 1
          console.head.level shouldBe ConsoleReportLevel.Error
          console.head.text should include(SubmissionResult.Failure.show)
          console.head.detailPreview.value shouldBe WebPreviewRequest(
            url = "https://hackerrank.com/contests/projecteuler/challenges/euler001/submissions/code/9000001234",
            host = CodeDojo.HackerRank.domain,
            title = "9000001234"
          )
        }
      }
    }

    "maps HackerRank verdict statuses including CompilationError compileMessage and falls back to Unknown on mid-flight error" in {
      HackerRankSubmissionAdapter.toSubmissionResult("Accepted") shouldBe SubmissionResult.Success
      HackerRankSubmissionAdapter.toSubmissionResult("Wrong Answer") shouldBe SubmissionResult.Failure
      HackerRankSubmissionAdapter.toSubmissionResult("Compilation error") shouldBe SubmissionResult.CompilationError
      HackerRankSubmissionAdapter.toSubmissionResult("Terminated due to timeout") shouldBe SubmissionResult.Timeout
      HackerRankSubmissionAdapter.toSubmissionResult("Processing") shouldBe SubmissionResult.Processing
      HackerRankSubmissionAdapter.toSubmissionResult("Runtime Error") shouldBe SubmissionResult.RuntimeError
      HackerRankSubmissionAdapter.toSubmissionResult("Something Unexpected") shouldBe SubmissionResult.Unknown

      SqliteTestSupport.withMigratedDatabase { dsl =>
        val item = seedHackerRankChallenge(dsl, challengeId = 220L, slug = "solve-me-first")
        val missingItem = ChallengeSettingsStateItem(
          challengeId = ChallengeId(888L),
          challengeLanguageId = ChallengeLanguageId(888L),
          codeDojo = CodeDojo.HackerRank,
          language = Language.Python,
          solutionId = SolutionId(888L),
          testCases = Nil,
          defaultTestCases = Nil
        )

        val ceApi = new StubHackerRankApi {
          override def submitAnswer(
            challengeSlug: String,
            contest: HackerRankContest,
            language: Language,
            langVer: LanguageVersion,
            code: String
          ): Stream[IO, HackerRankSubmissionResponse] =
            Stream.emit(
              HackerRankSubmissionResponse(
                id = 444555L,
                challengeId = 1L,
                status = "Compilation error",
                scoreProcessed = 3,
                solved = 0,
                partial = 0,
                compileStatus = Some(1),
                compileMessage = Some("error: expected ';' before '}' token"),
                testcaseStatus = Nil,
                testcaseMessage = Nil,
                codecheckerSignal = Nil,
                codecheckerTime = Nil,
                stderr = None
              )
            )
        }

        val failingApi = new StubHackerRankApi {
          override def submitAnswer(
            challengeSlug: String,
            contest: HackerRankContest,
            language: Language,
            langVer: LanguageVersion,
            code: String
          ): Stream[IO, HackerRankSubmissionResponse] =
            Stream.emit(
              HackerRankSubmissionResponse(
                id = 444666L,
                challengeId = 1L,
                status = "Processing",
                scoreProcessed = 0,
                solved = 0,
                partial = 0,
                compileStatus = None,
                compileMessage = None,
                testcaseStatus = Nil,
                testcaseMessage = Nil,
                codecheckerSignal = Nil,
                codecheckerTime = Nil,
                stderr = None
              )
            ) ++ Stream.raiseError[IO](new RuntimeException("HackerRank polling timeout"))
        }

        for {
          (uiPort, _) <- makeUiPort()
          pipeline     = new SubmissionPipeline(Resource.pure(dsl), uiPort, () => fixedNow)
          missingErr  <- pipeline.submit(new HackerRankSubmissionAdapter(ceApi), missingItem, IO.pure("pass")).attempt
          ceRes       <- pipeline.submit(new HackerRankSubmissionAdapter(ceApi), item, IO.pure(pythonWithRegion("bad")))
          failErr     <- pipeline.submit(new HackerRankSubmissionAdapter(failingApi), item, IO.pure(pythonWithRegion("pass"))).attempt
          console     <- uiPort.consoleMessages
        } yield {
          missingErr.left.toOption.value shouldBe a[IllegalStateException]
          failErr.left.toOption.value.getMessage shouldBe "HackerRank polling timeout"

          val ceRow = findSubmission(dsl, ceRes.submissionId).value
          ceRow.getResult shouldBe SubmissionResult.CompilationError.value
          ceRow.getMessage shouldBe "error: expected ';' before '}' token"
          findHackerRankCases(dsl, ceRes.submissionId) shouldBe empty

          // Console received only the completed CompilationError submission, not the failed one
          console should have size 1
          console.head.level shouldBe ConsoleReportLevel.Error
          console.head.text should include("error: expected ';' before '}' token")

          // Failed submission row transitioned from Processing -> Unknown with error message
          val failedRow = findAllSubmissions(dsl).find(_.getId != ceRes.submissionId.value).value
          failedRow.getResult shouldBe SubmissionResult.Unknown.value
          failedRow.getMessage shouldBe "HackerRank polling timeout"
          failedRow.getDojosubmissionid shouldBe "444666"
        }
      }
    }

    "handles detailUrl edge cases, compileMessage fallbacks, and idempotent LEETCODE_SUBMISSION persistence" in {
      LeetCodeSubmissionAdapter.detailUrl(CodeDojo.LeetCode, "two-sum", "123") shouldBe
        "https://leetcode.com/problems/two-sum/submissions/123/"
      LeetCodeSubmissionAdapter.detailUrl(CodeDojo.LeetCodeCN, "two-sum", "123") shouldBe
        "https://leetcode.cn/problems/two-sum/submissions/123/"
      HackerRankSubmissionAdapter.detailUrl(None, "solve-me-first", "456") shouldBe
        "https://hackerrank.com/challenges/solve-me-first/submissions/code/456"
      HackerRankSubmissionAdapter.detailUrl(Some("projecteuler"), "euler001", "789") shouldBe
        "https://hackerrank.com/contests/projecteuler/challenges/euler001/submissions/code/789"
      HackerRankSubmissionAdapter.detailUrl(HackerRankContest.Master, "solve-me-first", "456") shouldBe
        "https://hackerrank.com/challenges/solve-me-first/submissions/code/456"
      HackerRankSubmissionAdapter.detailUrl(HackerRankContest.ProjectEuler, "euler001", "789") shouldBe
        "https://hackerrank.com/contests/projecteuler/challenges/euler001/submissions/code/789"

      SqliteTestSupport.withMigratedDatabase { dsl =>
        val lcItem = seedLeetCodeChallenge(dsl, CodeDojo.LeetCode, challengeId = 310L)
        val hrItem = seedHackerRankChallenge(dsl, challengeId = 320L)

        val lcAdapter = new LeetCodeSubmissionAdapter(
          CodeDojo.LeetCode,
          new StubLeetCodeApi {
            override def submitAnswer(
              id: String,
              slug: String,
              language: Language,
              languageVersion: LanguageVersion,
              code: String
            ): Stream[IO, LeetCodeSubmitAnswerResult] =
              Stream.emits(
                List(
                  sampleLeetCodeSuccess(
                    submissionId = "2001",
                    statusMsg = "Compile Error",
                    compileError = Some("fallback compile error"),
                    fullCompileError = None
                  ),
                  sampleLeetCodeSuccess(
                    submissionId = "2001",
                    statusMsg = "Runtime Error",
                    runtimeError = Some("fallback runtime error"),
                    fullRuntimeError = None
                  )
                )
              )
          }
        )

        val hrAdapter = new HackerRankSubmissionAdapter(
          new StubHackerRankApi {
            override def submitAnswer(
              challengeSlug: String,
              contest: HackerRankContest,
              language: Language,
              langVer: LanguageVersion,
              code: String
            ): Stream[IO, HackerRankSubmissionResponse] =
              Stream.emit(
                HackerRankSubmissionResponse(
                  id = 3001L,
                  challengeId = 1L,
                  status = "Compilation error",
                  scoreProcessed = 3,
                  solved = 0,
                  partial = 0,
                  compileStatus = Some(1),
                  compileMessage = Some(""),
                  testcaseStatus = Nil,
                  testcaseMessage = Nil,
                  codecheckerSignal = Nil,
                  codecheckerTime = Nil,
                  stderr = None
                )
              )
          }
        )

        val lcReq = lcAdapter.prepareRequest(dsl, lcItem)
        val hrReq = hrAdapter.prepareRequest(dsl, hrItem)
        lcAdapter.submissionDetailUrl(lcReq, "") shouldBe None
        hrAdapter.submissionDetailUrl(hrReq, "") shouldBe None

        for {
          (uiPort, _) <- makeUiPort()
          pipeline     = new SubmissionPipeline(Resource.pure(dsl), uiPort, () => fixedNow)
          lcRes       <- pipeline.submit(lcAdapter, lcItem, IO.pure(pythonWithRegion("pass")))
          hrRes       <- pipeline.submit(hrAdapter, hrItem, IO.pure(pythonWithRegion("pass")))
        } yield {
          val lcRow = findSubmission(dsl, lcRes.submissionId).value
          lcRow.getResult shouldBe SubmissionResult.RuntimeError.value
          lcRow.getMessage shouldBe "fallback runtime error"
          findLeetCodeSubmission(dsl, lcRes.submissionId) shouldBe defined

          val hrRow = findSubmission(dsl, hrRes.submissionId).value
          hrRow.getResult shouldBe SubmissionResult.CompilationError.value
          hrRow.getMessage shouldBe "Compilation error"
        }
      }
    }
  }

  "BaseCodeEvaluationService shared code loading and region extraction" - {
    "delegates code-region extraction to SubmissionCodeLoader and rejects mismatched dojos" in {
      val lcItem = ChallengeSettingsStateItem(
        challengeId = ChallengeId(1L),
        challengeLanguageId = ChallengeLanguageId(2L),
        codeDojo = CodeDojo.LeetCode,
        language = Language.Python,
        solutionId = SolutionId(3L),
        testCases = Nil,
        defaultTestCases = Nil
      )
      val hrItem = ChallengeSettingsStateItem(
        challengeId = ChallengeId(4L),
        challengeLanguageId = ChallengeLanguageId(5L),
        codeDojo = CodeDojo.HackerRank,
        language = Language.Python,
        solutionId = SolutionId(6L),
        testCases = Nil,
        defaultTestCases = Nil
      )
      val rawCode = pythonWithRegion("def solve(): return 42")

      for {
        capturedCodeRef <- Ref.of[IO, Option[String]](None)
        reportedRef     <- Ref.of[IO, Option[(SubmissionResult, String)]](None)
        service = new BaseCodeEvaluationService(null, CodeDojo.LeetCode) {
          override type EvaluationRequest  = String
          override type EvaluationResponse = String

          override protected def prepareRequest(
            item: ChallengeSettingsStateItem,
            customTestCases: Option[List[TestCase]]
          ): IO[String] = IO.pure(s"req-${item.challengeId}")

          override protected def callApi(
            request: String,
            code: String,
            customTestCases: Option[List[TestCase]]
          ): Stream[IO, String] =
            Stream.eval(capturedCodeRef.set(Some(code))).as("ok")

          override protected def handleEvaluationResponse(
            response: String,
            request: String,
            code: String,
            customTestCases: Option[List[TestCase]]
          ): IO[EvaluationResponseInfo] =
            IO.pure(EvaluationResponseInfo(SubmissionResult.Success, s"$request:$response"))

          override protected def reportEvaluationResult(
            lastResponseInfo: EvaluationResponseInfo,
            lastResponse: String
          ): IO[Unit] =
            reportedRef.set(Some((lastResponseInfo.result, lastResponseInfo.message)))
        }
        mismatch <- service.evaluateCode(hrItem, IO.pure(rawCode), None).attempt
        _        <- service.evaluateCode(lcItem, IO.pure(rawCode), None)
        sentCode <- capturedCodeRef.get
        reported <- reportedRef.get
      } yield {
        mismatch.left.toOption.value shouldBe a[IllegalAccessException]
        val expectedExtracted = SubmissionCodeLoader.extractCode(CodeDojo.LeetCode, Language.Python, rawCode)
        sentCode.value shouldBe expectedExtracted
        sentCode.value should include("def solve(): return 42")
        sentCode.value should not include "local helper"
        sentCode.value should not include "local footer"
        reported.value shouldBe (SubmissionResult.Success, "req-1:ok")
      }
    }
  }
}
