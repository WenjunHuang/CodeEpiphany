package com.wenjunhuang.codeepiphany.services.submission

import cats.effect.{ Deferred, IO, Ref, Resource }
import cats.effect.testing.scalatest.AsyncIOSpec
import cats.syntax.all.*
import com.wenjunhuang.codeepiphany.PluginBundle
import com.wenjunhuang.codeepiphany.atcoder.models.{
  AtCoderChallengeData,
  AtCoderContest,
  AtCoderProblem,
  AtCoderSubmissionResponse,
  AtCoderUserInfo
}
import com.wenjunhuang.codeepiphany.atcoder.services.{ AtCoderApi, AtCoderSubmissionAdapter }
import com.wenjunhuang.codeepiphany.codeforces.models.{
  CodeForcesChallengeData,
  CodeForcesProblem,
  CodeForcesProblemStatistics,
  CodeForcesSubmissionResponse,
  CodeForcesUserInfo
}
import com.wenjunhuang.codeepiphany.codeforces.services.{ CodeForcesApi, CodeForcesSubmissionAdapter }
import com.wenjunhuang.codeepiphany.database.SqliteTestSupport
import com.wenjunhuang.codeepiphany.database.Tables.*
import com.wenjunhuang.codeepiphany.database.tables.records.SolutionSubmissionRecord
import com.wenjunhuang.codeepiphany.luogu.models.{
  LuoGuChallengeData,
  LuoGuChallengeItem,
  LuoGuDifficulty,
  LuoGuQuestionBank,
  LuoGuSearchOrderBy,
  LuoGuSubmissionResponse,
  LuoGuTag,
  LuoGuUserInfo
}
import com.wenjunhuang.codeepiphany.luogu.services.{ AnswerCaptcha, LuoGuApi, LuoGuSubmissionAdapter }
import com.wenjunhuang.codeepiphany.model.{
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
  WebPreviewLauncher,
  WebPreviewRequest
}
import com.wenjunhuang.codeepiphany.services.http.CookieStore
import com.wenjunhuang.codeepiphany.settings.ChallengeSettings.ChallengeSettingsStateItem
import fs2.Stream
import org.http4s.{ HttpRoutes, UrlForm }
import org.http4s.client.Client
import org.http4s.dsl.io.*
import org.jooq.DSLContext
import org.scalatest.OptionValues
import org.scalatest.freespec.AsyncFreeSpec
import org.scalatest.matchers.should.Matchers
import org.typelevel.ci.CIString
import scodec.bits.ByteVector

import java.net.HttpCookie
import java.time.LocalDateTime
import java.util.concurrent.CancellationException
import scala.concurrent.duration.*
import scala.jdk.OptionConverters.*

class SubmissionPipelineSpec extends AsyncFreeSpec with AsyncIOSpec with Matchers with OptionValues {

  private val fixedNow = LocalDateTime.of(2026, 6, 15, 10, 30, 0)

  private final class RecordingUiPort(
    consoleRef: Ref[IO, List[SubmissionConsoleMessage]],
    openedPreviewsRef: Ref[IO, List[AuthenticatedWebPreview]],
    verificationRequestsRef: Ref[IO, List[BrowserVerificationRequest]],
    imageCaptchaRequestsRef: Ref[IO, List[ImageCaptchaRequest]],
    previewOpener: AuthenticatedWebPreviewOpener,
    onBrowserVerification: BrowserVerificationRequest => IO[String],
    onImageCaptcha: ImageCaptchaRequest => IO[String]
  ) extends SubmissionUiPort {
    override def reportSubmissionResult(message: SubmissionConsoleMessage): IO[Unit] =
      consoleRef.update(_ :+ message)

    override def openWebPreview(request: WebPreviewRequest): IO[Unit] =
      previewOpener.open(request).void

    override def requestBrowserVerification(request: BrowserVerificationRequest): IO[String] =
      verificationRequestsRef.update(_ :+ request) *> onBrowserVerification(request)

    override def requestImageCaptcha(request: ImageCaptchaRequest): IO[String] =
      imageCaptchaRequestsRef.update(_ :+ request) *> onImageCaptcha(request)

    def consoleMessages: IO[List[SubmissionConsoleMessage]]              = consoleRef.get
    def openedPreviews: IO[List[AuthenticatedWebPreview]]                = openedPreviewsRef.get
    def verificationRequests: IO[List[BrowserVerificationRequest]]       = verificationRequestsRef.get
    def imageCaptchaRequests: IO[List[ImageCaptchaRequest]]              = imageCaptchaRequestsRef.get
  }

  private def makeUiPort(
    initialCookies: Map[CIString, List[HttpCookie]] = Map.empty,
    onBrowserVerification: BrowserVerificationRequest => IO[String] = req =>
      IO.raiseError(new CancellationException(PluginBundle.message(req.cancelledKey))),
    onImageCaptcha: ImageCaptchaRequest => IO[String] = req =>
      IO.raiseError(new CancellationException(PluginBundle.message(req.cancelledKey)))
  ): IO[(RecordingUiPort, CookieStore)] =
    for {
      cookieStore <- CookieStore.inMemory(initialCookies)
      consoleRef  <- Ref.of[IO, List[SubmissionConsoleMessage]](Nil)
      previewsRef <- Ref.of[IO, List[AuthenticatedWebPreview]](Nil)
      verReqRef   <- Ref.of[IO, List[BrowserVerificationRequest]](Nil)
      imgReqRef   <- Ref.of[IO, List[ImageCaptchaRequest]](Nil)
      launcher = new WebPreviewLauncher {
        override def open(preview: AuthenticatedWebPreview): IO[Unit] =
          previewsRef.update(_ :+ preview)
      }
      previewOpener = new AuthenticatedWebPreviewOpener(cookieStore, launcher)
      uiPort = new RecordingUiPort(
        consoleRef = consoleRef,
        openedPreviewsRef = previewsRef,
        verificationRequestsRef = verReqRef,
        imageCaptchaRequestsRef = imgReqRef,
        previewOpener = previewOpener,
        onBrowserVerification = onBrowserVerification,
        onImageCaptcha = onImageCaptcha
      )
    } yield (uiPort, cookieStore)

  private def seedChallengeBase(
    dsl: DSLContext,
    challengeId: Long,
    challengeLanguageId: Long,
    solutionId: Long,
    dojo: CodeDojo,
    dojoId: String,
    language: Language,
    languageVersion: LanguageVersion
  ): ChallengeSettingsStateItem = {
    dsl
      .newRecord(CHALLENGE)
      .setId(challengeId)
      .setTitle(s"Problem $dojoId")
      .setSlug(dojoId)
      .setDojo(dojo.value)
      .setDojoid(dojoId)
      .setDifficulty("1000")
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

  private def seedAtCoderChallenge(
    dsl: DSLContext,
    contestId: String = "abc350",
    problemId: String = "abc350_a",
    language: Language = Language.Cpp,
    languageVersion: LanguageVersion = LanguageVersion.SpecificVersion("20(GCC 12.2)")
  ): ChallengeSettingsStateItem = {
    val item = seedChallengeBase(dsl, 100L, 101L, 102L, CodeDojo.AtCoder, problemId, language, languageVersion)
    dsl
      .newRecord(ATCODER_CHALLENGE)
      .setId(100L)
      .setContestid(contestId)
      .setProblemindex("A")
      .setTitle("A - Past ABCs")
      .store()
    item
  }

  private def seedCodeForcesChallenge(
    dsl: DSLContext,
    contestId: Long = 1900L,
    index: String = "A",
    problemSetName: Option[String] = None,
    language: Language = Language.Cpp,
    languageVersion: LanguageVersion = LanguageVersion.SpecificVersion("20(GCC 13.2)")
  ): ChallengeSettingsStateItem = {
    val dojoId = s"${contestId}$index"
    val item   = seedChallengeBase(dsl, 200L, 201L, 202L, CodeDojo.CodeForces, dojoId, language, languageVersion)
    dsl
      .newRecord(CODEFORCES_CHALLENGE)
      .setId(200L)
      .setContestid(contestId)
      .setIndex(index)
      .setProblemsetname(problemSetName.orNull)
      .store()
    item
  }

  private def seedLuoGuChallenge(
    dsl: DSLContext,
    problemId: String = "P1001",
    language: Language = Language.Cpp,
    languageVersion: LanguageVersion = LanguageVersion.SpecificVersion("17")
  ): ChallengeSettingsStateItem =
    seedChallengeBase(dsl, 300L, 301L, 302L, CodeDojo.LuoGu, problemId, language, languageVersion)

  private def findSubmission(dsl: DSLContext, submissionId: SubmissionId): Option[SolutionSubmissionRecord] =
    dsl
      .selectFrom(SOLUTION_SUBMISSION)
      .where(SOLUTION_SUBMISSION.ID.eq(submissionId.value))
      .fetchOptional()
      .toScala

  private def findAllSubmissions(dsl: DSLContext): List[SolutionSubmissionRecord] = {
    import scala.jdk.CollectionConverters.*
    dsl.selectFrom(SOLUTION_SUBMISSION).fetch().asScala.toList
  }

  private def cppWithRegion(innerBody: String): String =
    s"""// local-only header
       |// ${Constants.SUBMIT_CODE_REGION_BEGIN}
       |$innerBody
       |// ${Constants.SUBMIT_CODE_REGION_END}
       |// local-only footer
       |""".stripMargin

  private abstract class StubAtCoderApi extends AtCoderApi {
    override def checkLogin(): IO[Boolean]                                               = IO.pure(true)
    override def getUserInfo: IO[AtCoderUserInfo]                                        = IO.raiseError(new UnsupportedOperationException)
    override def getAllProblems: IO[List[AtCoderProblem]]                                = IO.pure(Nil)
    override def getAllContests: IO[List[AtCoderContest]]                                = IO.pure(Nil)
    override def getAllProblemDifficulty: IO[Map[String, Int]]                           = IO.pure(Map.empty)
    override def getChallengeData(c: String, p: String): IO[Option[AtCoderChallengeData]] = IO.pure(None)
  }

  private abstract class StubCodeForcesApi extends CodeForcesApi {
    override def getAllProblemSets: IO[List[(CodeForcesProblem, CodeForcesProblemStatistics)]] = IO.pure(Nil)
    override def checkLogin(): IO[Boolean]                                                     = IO.pure(true)
    override def getProblemTags: IO[List[String]]                                              = IO.pure(Nil)
    override def getChallengeData(
      problemsetName: Option[String],
      contestId: Long,
      index: String
    ): IO[Option[CodeForcesChallengeData]] = IO.pure(None)
    override def getUserInfo: IO[CodeForcesUserInfo] = IO.raiseError(new UnsupportedOperationException)
  }

  private abstract class StubLuoGuApi extends LuoGuApi {
    override def checkLogin(): IO[Boolean]   = IO.pure(true)
    override def getUserInfo: IO[LuoGuUserInfo] = IO.raiseError(new UnsupportedOperationException)
    override def searchChallenges(
      difficulties: Option[LuoGuDifficulty],
      luoguType: Option[LuoGuQuestionBank],
      tags: List[LuoGuTag],
      keyword: Option[String],
      orderBy: Option[(LuoGuSearchOrderBy, OrderDirection)],
      page: Int
    ): IO[(Int, List[LuoGuChallengeItem])] = IO.pure((0, Nil))
    override def getChallengeData(pid: String): IO[LuoGuChallengeData] = IO.raiseError(new UnsupportedOperationException)
  }

  "SubmissionPipeline" - {

    "code loading and submission-region extraction" - {
      "extracts region code per language while persisting both raw localCode and extracted submitCode" in {
        SqliteTestSupport.withMigratedDatabase { dsl =>
          val item    = seedAtCoderChallenge(dsl)
          val rawCode = cppWithRegion("int main() { return 0; }")

          for {
            capturedCodeRef <- Ref.of[IO, Option[String]](None)
            (uiPort, _) <- makeUiPort(
              onBrowserVerification = _ => IO.pure("csrf-1,turnstile-1")
            )
            api = new StubAtCoderApi {
              override def submitAnswer(
                contestId: String,
                problemId: String,
                languageId: String,
                code: String,
                getCSRFAndTurnstile: IO[(String, String)]
              ): Stream[IO, AtCoderSubmissionResponse] =
                Stream.eval(capturedCodeRef.set(Some(code)) *> getCSRFAndTurnstile).as(
                  AtCoderSubmissionResponse("99001", contestId, 100, SubmissionResult.Success, "All AC")
                )
            }
            pipeline = new SubmissionPipeline(Resource.pure(dsl), uiPort, () => fixedNow)
            result  <- pipeline.submit(new AtCoderSubmissionAdapter(api), item, IO.pure(rawCode))
            sent    <- capturedCodeRef.get
          } yield {
            val expectedExtracted = SubmissionCodeLoader.extractCode(CodeDojo.AtCoder, Language.Cpp, rawCode)
            expectedExtracted should include("int main() { return 0; }")
            expectedExtracted should not include ("local-only header")
            expectedExtracted should not include ("local-only footer")
            sent.value shouldBe expectedExtracted

            val row = findSubmission(dsl, result.submissionId).value
            row.getLocalcode shouldBe rawCode
            row.getSubmitcode shouldBe expectedExtracted
            row.getSubmitdatetime shouldBe fixedNow
          }
        }
      }

      "rejects mismatched challenge dojo before creating a SQLite submission row" in {
        SqliteTestSupport.withMigratedDatabase { dsl =>
          val cfItem = seedCodeForcesChallenge(dsl)

          for {
            (uiPort, _) <- makeUiPort()
            api = new StubAtCoderApi {
              override def submitAnswer(
                contestId: String,
                problemId: String,
                languageId: String,
                code: String,
                getCSRFAndTurnstile: IO[(String, String)]
              ): Stream[IO, AtCoderSubmissionResponse] =
                Stream.empty
            }
            pipeline = new SubmissionPipeline(Resource.pure(dsl), uiPort, () => fixedNow)
            outcome <- pipeline.submit(new AtCoderSubmissionAdapter(api), cfItem, IO.pure("code")).attempt
          } yield {
            outcome.left.toOption.value shouldBe a[IllegalAccessException]
            findAllSubmissions(dsl) shouldBe empty
          }
        }
      }

      "extracts Python submission region with hash comments and leaves no orphaned row when code loading or request lookup fails" in {
        SqliteTestSupport.withMigratedDatabase { dsl =>
          val pythonCode =
            s"""# local helper
               |# ${Constants.SUBMIT_CODE_REGION_BEGIN}
               |print(42)
               |# ${Constants.SUBMIT_CODE_REGION_END}
               |# trailing comment
               |""".stripMargin
          val extracted = SubmissionCodeLoader.extractCode(CodeDojo.LuoGu, Language.Python, pythonCode)
          extracted should include("print(42)")
          extracted should not include "local helper"
          extracted should not include "trailing comment"

          val item = seedLuoGuChallenge(dsl, problemId = "P1009")
          val missingItem = ChallengeSettingsStateItem(
            challengeId = ChallengeId(9999L),
            challengeLanguageId = ChallengeLanguageId(9999L),
            codeDojo = CodeDojo.LuoGu,
            language = Language.Cpp,
            solutionId = SolutionId(9999L),
            testCases = Nil,
            defaultTestCases = Nil
          )

          for {
            (uiPort, _) <- makeUiPort()
            api = new StubLuoGuApi {
              override def submitAnswer(
                pid: String,
                langId: String,
                code: String,
                captchaNeeded: AnswerCaptcha => IO[String]
              ): Stream[IO, LuoGuSubmissionResponse] =
                Stream.empty
            }
            pipeline = new SubmissionPipeline(Resource.pure(dsl), uiPort, () => fixedNow)
            loadFail <- pipeline
              .submit(new LuoGuSubmissionAdapter(api), item, IO.raiseError(new RuntimeException("disk read error")))
              .attempt
            missingFail <- pipeline
              .submit(new LuoGuSubmissionAdapter(api), missingItem, IO.pure(cppWithRegion("int main(){}")))
              .attempt
          } yield {
            loadFail.left.toOption.value.getMessage shouldBe "disk read error"
            missingFail.left.toOption.value shouldBe a[IllegalStateException]
            findAllSubmissions(dsl) shouldBe empty
          }
        }
      }
    }

    "AtCoder submission lifecycle" - {
      "persists Processing -> intermediate -> Success transitions, interpolates verdict message in console, and delegates authenticated preview" in {
        SqliteTestSupport.withMigratedDatabase { dsl =>
          val item = seedAtCoderChallenge(dsl, contestId = "abc350", problemId = "abc350_a")
          val cookies = Map(
            CodeDojo.AtCoder.domain    -> List(new HttpCookie("REVEL_SESSION", "atcoder-cookie")),
            CodeDojo.CodeForces.domain -> List(new HttpCookie("JSESSIONID", "cf-other-cookie"))
          )

          for {
            observedDbStatesRef <- Ref.of[IO, List[(String, Option[String])]](Nil)
            observedTokensRef   <- Ref.of[IO, Option[(String, String)]](None)
            (uiPort, _) <- makeUiPort(
              initialCookies = cookies,
              onBrowserVerification = _ => IO.pure("at-csrf-token,at-turnstile-token")
            )
            api = new StubAtCoderApi {
              override def submitAnswer(
                contestId: String,
                problemId: String,
                languageId: String,
                code: String,
                getCSRFAndTurnstile: IO[(String, String)]
              ): Stream[IO, AtCoderSubmissionResponse] = {
                val snapshotInitial = IO.delay {
                  val row = findAllSubmissions(dsl).head
                  (row.getResult, Option(row.getDojosubmissionid))
                }.flatMap(s => observedDbStatesRef.update(_ :+ s))

                Stream.eval(snapshotInitial *> getCSRFAndTurnstile.flatTap(t => observedTokensRef.set(Some(t)))) >>
                  Stream.emits(
                    List(
                      AtCoderSubmissionResponse("52599999", contestId, 0, SubmissionResult.Processing, "Judging 1/5"),
                      AtCoderSubmissionResponse("52599999", contestId, 300, SubmissionResult.Success, "Score: 300")
                    )
                  ).evalTap { resp =>
                    if resp.result == SubmissionResult.Success then
                      // Before the Success response is persisted, the previous Processing event should already be committed in SQLite.
                      IO.delay {
                        val row = findAllSubmissions(dsl).head
                        (row.getResult, Option(row.getDojosubmissionid))
                      }.flatMap(s => observedDbStatesRef.update(_ :+ s))
                    else IO.unit
                  }
              }
            }
            pipeline = new SubmissionPipeline(Resource.pure(dsl), uiPort, () => fixedNow)
            result  <- pipeline.submit(new AtCoderSubmissionAdapter(api), item, IO.pure(cppWithRegion("int main(){}")))
            states  <- observedDbStatesRef.get
            tokens  <- observedTokensRef.get
            console <- uiPort.consoleMessages
            verReqs <- uiPort.verificationRequests
            _       <- uiPort.openWebPreview(console.head.detailPreview.value)
            opens   <- uiPort.openedPreviews
          } yield {
            // 1. Initial row was Processing with no dojoSubmissionId; after first streamed event it had dojoSubmissionId=52599999
            states shouldBe List(
              (SubmissionResult.Processing.value, None),
              (SubmissionResult.Processing.value, Some("52599999"))
            )

            // 2. Final SQLite row persisted Success, message, and dojoSubmissionId
            val finalRow = findSubmission(dsl, result.submissionId).value
            finalRow.getResult shouldBe SubmissionResult.Success.value
            finalRow.getMessage shouldBe "Score: 300"
            finalRow.getDojosubmissionid shouldBe "52599999"

            // 3. Turnstile verification request carried AtCoder URL, host, localization keys, and valid script
            tokens.value shouldBe ("at-csrf-token", "at-turnstile-token")
            verReqs should have size 1
            val verReq = verReqs.head
            verReq.dojo shouldBe CodeDojo.AtCoder
            verReq.pageSource shouldBe VerificationPageSource.RemoteUrl(
              "https://atcoder.jp/contests/abc350/submit",
              CodeDojo.AtCoder.domain
            )
            verReq.titleKey shouldBe AtCoderSubmissionAdapter.TurnstileTitleKey
            verReq.cancelledKey shouldBe AtCoderSubmissionAdapter.TurnstileCancelledKey
            val script = verReq.buildInjectionScript(
              VerificationThemeContext("rgba(30, 30, 30, 1.0)", isDarkMode = true),
              expr => s"bridge($expr)"
            )
            script should include(AtCoderSubmissionAdapter.TurnstileSiteKey)
            script should include("theme: 'dark'")
            script should include("bridge(result)")

            // 4. Console pass output interpolates actual verdict message with zero literal placeholders
            console should have size 1
            val msg = console.head
            msg.level shouldBe ConsoleReportLevel.Info
            msg.dojo shouldBe CodeDojo.AtCoder
            msg.text should include(PluginBundle.message("submission.passed"))
            msg.text should include("Score: 300")
            msg.text should not include "${"
            msg.detailLinkLabel.value shouldBe PluginBundle.message("submissionResult.viewDetails")
            msg.detailPreview.value shouldBe WebPreviewRequest(
              url = "https://atcoder.jp/contests/abc350/submissions/52599999/",
              host = CodeDojo.AtCoder.domain,
              title = "52599999"
            )

            // 5. Unified authenticated web preview opener fetches only AtCoder cookies
            opens should have size 1
            opens.head.url shouldBe "https://atcoder.jp/contests/abc350/submissions/52599999/"
            opens.head.domain shouldBe "atcoder.jp"
            opens.head.title shouldBe "52599999"
            opens.head.cookies.map(c => (c.getName, c.getValue)) shouldBe List(("REVEL_SESSION", "atcoder-cookie"))
          }
        }
      }

      "works end-to-end with fixture-backed http4s AtCoderApi and real SQLite" in {
        SqliteTestSupport.withMigratedDatabase { dsl =>
          val item = seedAtCoderChallenge(dsl, contestId = "abc350", problemId = "abc350_a")
          val submitHtml =
            """<html><body>
              |  <table><tr><td class="submission-score" data-id="777001">0</td></tr></table>
              |</body></html>""".stripMargin
          val judgingHtml =
            """<html><body>
              |  <table><tr><td id="judge-status"><span title="Judging">WJ</span></td></tr></table>
              |</body></html>""".stripMargin
          val ceHtml =
            """<html><body>
              |  <table><tr><td id="judge-status"><span title="Compilation Error">CE</span></td></tr></table>
              |  <pre>Main.cpp:1:1: error: missing semicolon</pre>
              |</body></html>""".stripMargin

          for {
            pollCountRef <- Ref.of[IO, Int](0)
            routes = HttpRoutes.of[IO] {
              case req @ POST -> Root / "contests" / "abc350" / "submit" =>
                req.as[UrlForm].flatMap { form =>
                  form.getFirst("csrf_token") shouldBe Some("fixture-csrf")
                  form.getFirst("cf-turnstile-response") shouldBe Some("fixture-turnstile")
                  form.getFirst("data.LanguageId") shouldBe Some("5001")
                  Ok(submitHtml)
                }
              case GET -> Root / "contests" / "abc350" / "submissions" / "777001" =>
                pollCountRef.getAndUpdate(_ + 1).flatMap {
                  case 0 => Ok(judgingHtml)
                  case _ => Ok(ceHtml)
                }
            }
            (uiPort, cookieStore) <- makeUiPort(
              initialCookies = Map(CodeDojo.AtCoder.domain -> List(new HttpCookie("REVEL_SESSION", "sess"))),
              onBrowserVerification = _ => IO.pure("fixture-csrf,fixture-turnstile")
            )
            httpApi  = AtCoderApi(Client.fromHttpApp(routes.orNotFound), cookieStore, 1.millis)
            pipeline = new SubmissionPipeline(Resource.pure(dsl), uiPort, () => fixedNow)
            result  <- pipeline.submit(new AtCoderSubmissionAdapter(httpApi), item, IO.pure(cppWithRegion("broken")))
            console <- uiPort.consoleMessages
          } yield {
            val row = findSubmission(dsl, result.submissionId).value
            row.getResult shouldBe SubmissionResult.CompilationError.value
            row.getMessage shouldBe "Main.cpp:1:1: error: missing semicolon"
            row.getDojosubmissionid shouldBe "777001"

            console should have size 1
            console.head.level shouldBe ConsoleReportLevel.Error
            console.head.text should include(SubmissionResult.CompilationError.show)
            console.head.text should include("Main.cpp:1:1: error: missing semicolon")
          }
        }
      }
    }

    "CodeForces submission lifecycle and Turnstile localization" - {
      "uses CodeForces-specific Turnstile localization keys, interpolates console pass message, and supports problemset URLs" in {
        SqliteTestSupport.withMigratedDatabase { dsl =>
          val item = seedCodeForcesChallenge(
            dsl,
            contestId = 1900L,
            index = "A",
            problemSetName = Some("acmsguru")
          )
          val cookies = Map(
            CodeDojo.CodeForces.domain -> List(new HttpCookie("X-User", "tourist"))
          )

          for {
            capturedTokensRef <- Ref.of[IO, Option[(String, String, String, String)]](None)
            (uiPort, _) <- makeUiPort(
              initialCookies = cookies,
              onBrowserVerification = _ => IO.pure("cf-csrf,cf-turnstile,ftaa-val,bfaa-val")
            )
            api = new StubCodeForcesApi {
              override def submitAnswer(
                contestId: Long,
                index: String,
                problemsetName: Option[String],
                programTypeId: String,
                code: String,
                getCSRFAndTurnstile: IO[(String, String, String, String)]
              ): Stream[IO, CodeForcesSubmissionResponse] =
                Stream.eval(getCSRFAndTurnstile.flatTap(t => capturedTokensRef.set(Some(t)))) >>
                  Stream.emits(
                    List(
                      CodeForcesSubmissionResponse(
                        submissionId = 240000001L,
                        when = fixedNow,
                        who = "tourist",
                        problemContestIdIndex = "1900A",
                        problemName = "Cover in Water",
                        lang = "GNU C++20",
                        verdict = "Running on test 1",
                        time = "15 ms",
                        memory = "100 KB",
                        result = SubmissionResult.Processing,
                        message = ""
                      ),
                      CodeForcesSubmissionResponse(
                        submissionId = 240000001L,
                        when = fixedNow,
                        who = "tourist",
                        problemContestIdIndex = "1900A",
                        problemName = "Cover in Water",
                        lang = "GNU C++20",
                        verdict = "Accepted",
                        time = "31 ms",
                        memory = "200 KB",
                        result = SubmissionResult.Success,
                        message = "Accepted in 31 ms"
                      )
                    )
                  )
            }
            pipeline = new SubmissionPipeline(Resource.pure(dsl), uiPort, () => fixedNow)
            result  <- pipeline.submit(new CodeForcesSubmissionAdapter(api), item, IO.pure(cppWithRegion("int main(){}")))
            tokens  <- capturedTokensRef.get
            verReqs <- uiPort.verificationRequests
            console <- uiPort.consoleMessages
            _       <- uiPort.openWebPreview(console.head.detailPreview.value)
            opens   <- uiPort.openedPreviews
          } yield {
            tokens.value shouldBe ("cf-csrf", "cf-turnstile", "ftaa-val", "bfaa-val")

            // Localization fix: CodeForces uses its own keys rather than AtCoder keys
            verReqs should have size 1
            val verReq = verReqs.head
            verReq.dojo shouldBe CodeDojo.CodeForces
            verReq.titleKey shouldBe CodeForcesSubmissionAdapter.TurnstileTitleKey
            verReq.titleKey should not be AtCoderSubmissionAdapter.TurnstileTitleKey
            verReq.cancelledKey shouldBe CodeForcesSubmissionAdapter.TurnstileCancelledKey
            verReq.cancelledKey should not be AtCoderSubmissionAdapter.TurnstileCancelledKey

            val cfTitle  = PluginBundle.message(verReq.titleKey)
            val cfCancel = PluginBundle.message(verReq.cancelledKey)
            cfTitle should include("CodeForces")
            cfCancel should include("CodeForces")
            cfTitle should not be PluginBundle.message(AtCoderSubmissionAdapter.TurnstileTitleKey)
            cfCancel should not be PluginBundle.message(AtCoderSubmissionAdapter.TurnstileCancelledKey)

            val script = verReq.buildInjectionScript(
              VerificationThemeContext("rgba(255, 255, 255, 1.0)", isDarkMode = false),
              expr => s"cfBridge($expr)"
            )
            script should include(CodeForcesSubmissionAdapter.TurnstileSiteKey)
            script should include("theme: 'light'")
            script should include("window._ftaa")
            script should include("window._bfaa")
            script should include("cfBridge(result)")

            // Console pass output interpolates actual verdict message (missing s-interpolator bug fixed)
            console should have size 1
            console.head.level shouldBe ConsoleReportLevel.Info
            console.head.text should include(PluginBundle.message("submission.passed"))
            console.head.text should include("Accepted in 31 ms")
            console.head.text should not include "${"
            console.head.detailPreview.value shouldBe WebPreviewRequest(
              url = "https://codeforces.com/problemsets/acmsguru/submission/1900/240000001",
              host = CodeDojo.CodeForces.domain,
              title = "240000001"
            )

            // Preview opener resolves CodeForces cookies
            opens.head.cookies.map(c => (c.getName, c.getValue)) shouldBe List(("X-User", "tourist"))

            val row = findSubmission(dsl, result.submissionId).value
            row.getResult shouldBe SubmissionResult.Success.value
            row.getMessage shouldBe "Accepted in 31 ms"
            row.getDojosubmissionid shouldBe "240000001"
          }
        }
      }

      "builds standard problemset detail URL when problemSetName is empty and transitions to Unknown on cancelled Turnstile verification" in {
        SqliteTestSupport.withMigratedDatabase { dsl =>
          val item = seedCodeForcesChallenge(dsl, contestId = 1900L, index = "B", problemSetName = None)

          CodeForcesSubmissionAdapter.detailUrl(None, "1900", "240000002") shouldBe
            "https://codeforces.com/problemset/submission/1900/240000002"

          for {
            (uiPort, _) <- makeUiPort(
              onBrowserVerification = req =>
                IO.raiseError(new CancellationException(PluginBundle.message(req.cancelledKey)))
            )
            api = new StubCodeForcesApi {
              override def submitAnswer(
                contestId: Long,
                index: String,
                problemsetName: Option[String],
                programTypeId: String,
                code: String,
                getCSRFAndTurnstile: IO[(String, String, String, String)]
              ): Stream[IO, CodeForcesSubmissionResponse] =
                Stream.eval(getCSRFAndTurnstile).drain
            }
            pipeline = new SubmissionPipeline(Resource.pure(dsl), uiPort, () => fixedNow)
            outcome <- pipeline.submit(new CodeForcesSubmissionAdapter(api), item, IO.pure(cppWithRegion("int main(){}")))
              .attempt
            console <- uiPort.consoleMessages
          } yield {
            val err = outcome.left.toOption.value
            err shouldBe a[CancellationException]
            err.getMessage shouldBe PluginBundle.message(CodeForcesSubmissionAdapter.TurnstileCancelledKey)

            val rows = findAllSubmissions(dsl)
            rows should have size 1
            rows.head.getResult shouldBe SubmissionResult.Unknown.value
            rows.head.getMessage shouldBe PluginBundle.message(CodeForcesSubmissionAdapter.TurnstileCancelledKey)
            console shouldBe empty
          }
        }
      }
    }

    "LuoGu submission lifecycle (YiDun and image captcha)" - {
      "delegates YiDun interactive verification via LocalResource with safe JS string escaping and persists verdict" in {
        SqliteTestSupport.withMigratedDatabase { dsl =>
          val item     = seedLuoGuChallenge(dsl, problemId = "P1001")
          val trickCode = """const char* s = "`${backtick}`\"\\";"""

          for {
            receivedTokenRef <- Ref.of[IO, Option[String]](None)
            (uiPort, _) <- makeUiPort(
              initialCookies = Map(CodeDojo.LuoGu.domain -> List(new HttpCookie("_uid", "12345"))),
              onBrowserVerification = _ => IO.pure("yidun-validate-token")
            )
            api = new StubLuoGuApi {
              override def submitAnswer(
                pid: String,
                langId: String,
                code: String,
                captchaNeeded: AnswerCaptcha => IO[String]
              ): Stream[IO, LuoGuSubmissionResponse] =
                Stream.eval(
                  captchaNeeded(AnswerCaptcha.YiDun(code, "deadbeef01")).flatTap(t => receivedTokenRef.set(Some(t)))
                ) >> Stream.emits(
                  List(
                    LuoGuSubmissionResponse("203319861", SubmissionResult.Processing, ""),
                    LuoGuSubmissionResponse("203319861", SubmissionResult.Success, "")
                  )
                )
            }
            pipeline = new SubmissionPipeline(Resource.pure(dsl), uiPort, () => fixedNow)
            result  <- pipeline.submit(new LuoGuSubmissionAdapter(api), item, IO.pure(cppWithRegion(trickCode)))
            token   <- receivedTokenRef.get
            verReqs <- uiPort.verificationRequests
            console <- uiPort.consoleMessages
            _       <- uiPort.openWebPreview(console.head.detailPreview.value)
            opens   <- uiPort.openedPreviews
          } yield {
            token.value shouldBe "yidun-validate-token"

            verReqs should have size 1
            val req = verReqs.head
            req.dojo shouldBe CodeDojo.LuoGu
            req.pageSource shouldBe VerificationPageSource.LocalResource("webview", "luoguYiDun/index.html")
            req.hideUntilLoaded shouldBe false
            req.titleKey shouldBe LuoGuSubmissionAdapter.CaptchaTitleKey
            req.cancelledKey shouldBe LuoGuSubmissionAdapter.CaptchaCancelledKey

            val script = req.buildInjectionScript(
              VerificationThemeContext("rgba(0,0,0,1.0)", isDarkMode = true),
              expr => s"lgBridge($expr)"
            )
            script should startWith("window.showYiDunCaptcha(")
            script should include("\"deadbeef01\"")
            script should include("lgBridge(result)")
            // Backtick and ${...} are inside a JSON-quoted string literal, not an unescaped JS template literal
            script should not include "window.showYiDunCaptcha(`"

            val row = findSubmission(dsl, result.submissionId).value
            row.getResult shouldBe SubmissionResult.Success.value
            row.getDojosubmissionid shouldBe "203319861"

            console should have size 1
            console.head.level shouldBe ConsoleReportLevel.Info
            console.head.text shouldBe PluginBundle.message("submission.passed")
            console.head.detailPreview.value shouldBe WebPreviewRequest(
              url = "https://luogu.com.cn/record/203319861",
              host = CodeDojo.LuoGu.domain,
              title = "203319861"
            )
            opens.head.cookies.map(c => (c.getName, c.getValue)) shouldBe List(("_uid", "12345"))
          }
        }
      }

      "delegates image captcha requests to UI port and reports CompilationError details" in {
        SqliteTestSupport.withMigratedDatabase { dsl =>
          val item       = seedLuoGuChallenge(dsl, problemId = "P1002")
          val imageBytes = ByteVector(1, 2, 3, 4)

          for {
            (uiPort, _) <- makeUiPort(onImageCaptcha = _ => IO.pure("ABCD"))
            api = new StubLuoGuApi {
              override def submitAnswer(
                pid: String,
                langId: String,
                code: String,
                captchaNeeded: AnswerCaptcha => IO[String]
              ): Stream[IO, LuoGuSubmissionResponse] =
                Stream.eval(captchaNeeded(AnswerCaptcha.Image(imageBytes))).flatMap { captcha =>
                  captcha shouldBe "ABCD"
                  Stream.emit(LuoGuSubmissionResponse("203319999", SubmissionResult.CompilationError, "syntax error"))
                }
            }
            pipeline = new SubmissionPipeline(Resource.pure(dsl), uiPort, () => fixedNow)
            result  <- pipeline.submit(new LuoGuSubmissionAdapter(api), item, IO.pure(cppWithRegion("bad")))
            imgReqs <- uiPort.imageCaptchaRequests
            console <- uiPort.consoleMessages
          } yield {
            imgReqs shouldBe List(
              ImageCaptchaRequest(
                dojo = CodeDojo.LuoGu,
                imageBytes = imageBytes,
                titleKey = LuoGuSubmissionAdapter.CaptchaTitleKey,
                cancelledKey = LuoGuSubmissionAdapter.CaptchaCancelledKey
              )
            )
            val row = findSubmission(dsl, result.submissionId).value
            row.getResult shouldBe SubmissionResult.CompilationError.value
            row.getMessage shouldBe "syntax error"

            console should have size 1
            console.head.level shouldBe ConsoleReportLevel.Error
            console.head.text should include(SubmissionResult.CompilationError.show)
            console.head.text should include("syntax error")
          }
        }
      }
    }

    "failure handling, cancellation, and transactional atomicity" - {
      "transitions Processing submission to Unknown with error message when stream fails mid-flight" in {
        SqliteTestSupport.withMigratedDatabase { dsl =>
          val item = seedAtCoderChallenge(dsl)

          for {
            (uiPort, _) <- makeUiPort(onBrowserVerification = _ => IO.pure("csrf,ts"))
            api = new StubAtCoderApi {
              override def submitAnswer(
                contestId: String,
                problemId: String,
                languageId: String,
                code: String,
                getCSRFAndTurnstile: IO[(String, String)]
              ): Stream[IO, AtCoderSubmissionResponse] =
                Stream.emit(AtCoderSubmissionResponse("52500001", contestId, 0, SubmissionResult.Processing, "")) ++
                  Stream.raiseError[IO](new RuntimeException("Upstream 502 Bad Gateway"))
            }
            pipeline = new SubmissionPipeline(Resource.pure(dsl), uiPort, () => fixedNow)
            outcome <- pipeline.submit(new AtCoderSubmissionAdapter(api), item, IO.pure(cppWithRegion("int main(){}")))
              .attempt
            console <- uiPort.consoleMessages
          } yield {
            outcome.left.toOption.value.getMessage shouldBe "Upstream 502 Bad Gateway"

            val rows = findAllSubmissions(dsl)
            rows should have size 1
            rows.head.getResult shouldBe SubmissionResult.Unknown.value
            rows.head.getMessage shouldBe "Upstream 502 Bad Gateway"
            rows.head.getDojosubmissionid shouldBe "52500001"
            console shouldBe empty
          }
        }
      }

      "transitions Processing submission to Unknown when execution fiber is cancelled mid-flight" in {
        SqliteTestSupport.withMigratedDatabase { dsl =>
          val item = seedLuoGuChallenge(dsl)

          for {
            started     <- Deferred[IO, Unit]
            (uiPort, _) <- makeUiPort()
            api = new StubLuoGuApi {
              override def submitAnswer(
                pid: String,
                langId: String,
                code: String,
                captchaNeeded: AnswerCaptcha => IO[String]
              ): Stream[IO, LuoGuSubmissionResponse] =
                Stream.eval(started.complete(()) *> IO.never[LuoGuSubmissionResponse])
            }
            pipeline = new SubmissionPipeline(Resource.pure(dsl), uiPort, () => fixedNow)
            fiber   <- pipeline.submit(new LuoGuSubmissionAdapter(api), item, IO.pure(cppWithRegion("int main(){}"))).start
            _       <- started.get
            _       <- fiber.cancel
          } yield {
            val rows = findAllSubmissions(dsl)
            rows should have size 1
            rows.head.getResult shouldBe SubmissionResult.Unknown.value
            rows.head.getMessage shouldBe "Submission cancelled"
          }
        }
      }

      "rolls back extra-table writes atomically when persistResponse throws and transitions submission to Unknown" in {
        SqliteTestSupport.withMigratedDatabase { dsl =>
          val item = seedChallengeBase(
            dsl,
            challengeId = 400L,
            challengeLanguageId = 401L,
            solutionId = 402L,
            dojo = CodeDojo.LeetCode,
            dojoId = "1",
            language = Language.Python,
            languageVersion = LanguageVersion.AnyVersion
          )

          val failingExtraTableAdapter = new SubmissionAdapter {
            override type Request  = String
            override type Response = String
            override val codeDojo: CodeDojo = CodeDojo.LeetCode

            override def prepareRequest(dsl: DSLContext, item: ChallengeSettingsStateItem): String = "two-sum"

            override def submit(request: String, processedCode: String, ui: SubmissionUiPort): Stream[IO, String] =
              Stream.emit("final-event")

            override def persistResponse(
              dsl: DSLContext,
              submissionId: SubmissionId,
              response: String
            ): SubmissionUpdate = {
              dsl
                .newRecord(LEETCODE_SUBMISSION)
                .setId(submissionId.value)
                .setStatusruntime("12 ms")
                .setStatusmemory("14 MB")
                .store()
              throw new IllegalStateException("Simulated extra-table persistence failure")
            }

            override def submissionDetailUrl(request: String, dojoSubmissionId: String): Option[String] = None
          }

          for {
            (uiPort, _) <- makeUiPort()
            pipeline     = new SubmissionPipeline(Resource.pure(dsl), uiPort, () => fixedNow)
            outcome     <- pipeline.submit(failingExtraTableAdapter, item, IO.pure("print(1)")).attempt
          } yield {
            outcome.left.toOption.value.getMessage shouldBe "Simulated extra-table persistence failure"

            // Extra-table write inside the failed transaction must be rolled back
            dsl.selectCount().from(LEETCODE_SUBMISSION).fetchOne(0, classOf[Int]) shouldBe 0

            // Base submission row must transition to Unknown with the failure message
            val rows = findAllSubmissions(dsl)
            rows should have size 1
            rows.head.getResult shouldBe SubmissionResult.Unknown.value
            rows.head.getMessage shouldBe "Simulated extra-table persistence failure"
          }
        }
      }

      "commits extra-table writes atomically with SOLUTION_SUBMISSION on success and handles malformed Turnstile payloads" in {
        SqliteTestSupport.withMigratedDatabase { dsl =>
          val lcItem = seedChallengeBase(
            dsl,
            challengeId = 410L,
            challengeLanguageId = 411L,
            solutionId = 412L,
            dojo = CodeDojo.LeetCode,
            dojoId = "2",
            language = Language.Python,
            languageVersion = LanguageVersion.AnyVersion
          )
          val atItem = seedAtCoderChallenge(dsl, contestId = "abc351", problemId = "abc351_a")

          val extraTableAdapter = new SubmissionAdapter {
            override type Request  = String
            override type Response = String
            override val codeDojo: CodeDojo = CodeDojo.LeetCode

            override def prepareRequest(dsl: DSLContext, item: ChallengeSettingsStateItem): String = "add-two-numbers"

            override def submit(request: String, processedCode: String, ui: SubmissionUiPort): Stream[IO, String] =
              Stream.emit("accepted")

            override def persistResponse(
              dsl: DSLContext,
              submissionId: SubmissionId,
              response: String
            ): SubmissionUpdate = {
              dsl
                .newRecord(LEETCODE_SUBMISSION)
                .setId(submissionId.value)
                .setStatusruntime("8 ms")
                .setStatusmemory("12 MB")
                .store()
              SubmissionUpdate(SubmissionResult.Success, "Runtime 8 ms", "lc-888")
            }

            override def submissionDetailUrl(request: String, dojoSubmissionId: String): Option[String] =
              Some(s"https://leetcode.com/problems/$request/submissions/$dojoSubmissionId/")
          }

          val atApi = new StubAtCoderApi {
            override def submitAnswer(
              contestId: String,
              problemId: String,
              languageId: String,
              code: String,
              getCSRFAndTurnstile: IO[(String, String)]
            ): Stream[IO, AtCoderSubmissionResponse] =
              Stream.eval(getCSRFAndTurnstile).drain
          }

          for {
            (uiPort, _) <- makeUiPort(onBrowserVerification = _ => IO.pure("malformed-no-comma"))
            pipeline     = new SubmissionPipeline(Resource.pure(dsl), uiPort, () => fixedNow)
            okRes       <- pipeline.submit(extraTableAdapter, lcItem, IO.pure("# codeepiphany begin\npass\n# codeepiphany end"))
            badTurn     <- pipeline.submit(new AtCoderSubmissionAdapter(atApi), atItem, IO.pure(cppWithRegion("int main(){}"))).attempt
          } yield {
            // Extra-table row committed alongside SOLUTION_SUBMISSION
            val lcRow = findSubmission(dsl, okRes.submissionId).value
            lcRow.getResult shouldBe SubmissionResult.Success.value
            lcRow.getDojosubmissionid shouldBe "lc-888"
            val extraRow = dsl
              .selectFrom(LEETCODE_SUBMISSION)
              .where(LEETCODE_SUBMISSION.ID.eq(okRes.submissionId.value))
              .fetchOptional()
              .toScala
              .value
            extraRow.getStatusruntime shouldBe "8 ms"

            // Malformed Turnstile payload failed cleanly and marked AtCoder row Unknown
            badTurn.left.toOption.value shouldBe a[IllegalArgumentException]
            val atRow = findAllSubmissions(dsl).find(_.getId != okRes.submissionId.value).value
            atRow.getResult shouldBe SubmissionResult.Unknown.value
            atRow.getMessage should include("Invalid CSRF and Turnstile response format")
          }
        }
      }

      "transitions LuoGu YiDun cancellation to Unknown with localized LuoGu cancellation message" in {
        SqliteTestSupport.withMigratedDatabase { dsl =>
          val item = seedLuoGuChallenge(dsl, problemId = "P1003")

          for {
            (uiPort, _) <- makeUiPort(
              onBrowserVerification = req =>
                IO.raiseError(new CancellationException(PluginBundle.message(req.cancelledKey)))
            )
            api = new StubLuoGuApi {
              override def submitAnswer(
                pid: String,
                langId: String,
                code: String,
                captchaNeeded: AnswerCaptcha => IO[String]
              ): Stream[IO, LuoGuSubmissionResponse] =
                Stream.eval(captchaNeeded(AnswerCaptcha.YiDun(code, "abcd"))).drain
            }
            pipeline = new SubmissionPipeline(Resource.pure(dsl), uiPort, () => fixedNow)
            outcome <- pipeline.submit(new LuoGuSubmissionAdapter(api), item, IO.pure(cppWithRegion("int main(){}")))
              .attempt
          } yield {
            val err = outcome.left.toOption.value
            err shouldBe a[CancellationException]
            err.getMessage shouldBe PluginBundle.message(LuoGuSubmissionAdapter.CaptchaCancelledKey)

            val rows = findAllSubmissions(dsl)
            rows should have size 1
            rows.head.getResult shouldBe SubmissionResult.Unknown.value
            rows.head.getMessage shouldBe PluginBundle.message(LuoGuSubmissionAdapter.CaptchaCancelledKey)
          }
        }
      }
    }

    "AuthenticatedWebPreviewOpener" - {
      "resolves host-scoped cookies via CookieStore including subdomain normalization and handles empty cookies" in {
        for {
          cookieStore <- CookieStore.inMemory(
            Map(
              CIString("www.luogu.com.cn") -> List(new HttpCookie("__client_id", "abc")),
              CodeDojo.AtCoder.domain      -> List(new HttpCookie("REVEL_SESSION", "xyz"))
            )
          )
          openedRef <- Ref.of[IO, List[AuthenticatedWebPreview]](Nil)
          launcher = new WebPreviewLauncher {
            override def open(preview: AuthenticatedWebPreview): IO[Unit] =
              openedRef.update(_ :+ preview)
          }
          opener = new AuthenticatedWebPreviewOpener(cookieStore, launcher)
          p1    <- opener.open(CodeDojo.LuoGu, "https://luogu.com.cn/record/42", "42")
          p2    <- opener.open(CodeDojo.CodeForces, "https://codeforces.com/problemset/submission/1/2", "2")
          opens <- openedRef.get
        } yield {
          p1.domain shouldBe "luogu.com.cn"
          p1.cookies.map(c => (c.getName, c.getValue)) shouldBe List(("__client_id", "abc"))
          p2.domain shouldBe "codeforces.com"
          p2.cookies shouldBe empty
          opens shouldBe List(p1, p2)
        }
      }
    }
  }
}
