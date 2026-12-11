package com.wenjunhuang.codeepiphany.atcoder.services

import cats.effect.{ IO, Ref }
import cats.effect.testing.scalatest.AsyncIOSpec
import com.wenjunhuang.codeepiphany.atcoder.models.{ AtCoderContest, AtCoderProblem, AtCoderSubmissionResponse, AtCoderUserInfo }
import com.wenjunhuang.codeepiphany.model.{ ApiError, CodeDojo, Language, LanguageVersion, SubmissionResult }
import com.wenjunhuang.codeepiphany.services.http.{ CookieStore, HttpClientManager }
import java.net.HttpCookie
import org.http4s.{ HttpRoutes, MediaType, ResponseCookie, UrlForm }
import org.http4s.client.Client
import org.http4s.dsl.io.*
import org.http4s.headers.{ `Content-Type`, Location }
import org.http4s.implicits.*
import org.scalatest.OptionValues
import org.scalatest.freespec.AsyncFreeSpec
import org.scalatest.matchers.should.Matchers

import scala.concurrent.duration.*

class AtCoderApiSpec extends AsyncFreeSpec with AsyncIOSpec with Matchers with OptionValues {

  private val fastPoll: FiniteDuration = 1.millis

  "AtCoderApi" - {

    "authentication and user info" - {
      "checkLogin returns true when authenticated cookies yield user-nav-tabs and false when unauthenticated or erroring" in {
        val routes = HttpRoutes.of[IO] { case req @ GET -> Root / "settings" =>
          val session = req.cookies.find(_.name == "REVEL_SESSION").map(_.content)
          session match {
            case Some("valid-session") =>
              Ok("""<html><body><div id="main-container"><ul id="user-nav-tabs"><li>Profile</li></ul></div></body></html>""")
            case Some("forbidden") =>
              Forbidden("forbidden")
            case _ =>
              Found(Location(uri"/login"))
          }
        case GET -> Root / "login" =>
          Ok("""<html><body><div id="main-container"><form>Login</form></div></body></html>""")
        }

        for {
          store <- CookieStore.inMemory(
            Map(CodeDojo.AtCoder.domain -> List(new HttpCookie("REVEL_SESSION", "valid-session")))
          )
          api          = AtCoderApi(Client.fromHttpApp(routes.orNotFound), store, fastPoll)
          loggedIn    <- api.checkLogin()
          _           <- store.clearCookiesForHost(CodeDojo.AtCoder.domain)
          loggedOut   <- api.checkLogin()
          _           <- store.updateCookiesForHost(CodeDojo.AtCoder.domain, List(new HttpCookie("REVEL_SESSION", "forbidden")))
          forbidden   <- api.checkLogin()
        } yield {
          loggedIn shouldBe true
          loggedOut shouldBe false
          forbidden shouldBe false
        }
      }

      "getUserInfo parses username and avatar URL, defaults missing avatar to empty, and raises NotFound when missing username" in {
        val routes = HttpRoutes.of[IO] {
          case req @ GET -> Root / "settings" =>
            req.cookies.find(_.name == "case").map(_.content) match {
              case Some("with-avatar") =>
                Ok("""<html><body><input id="ui.UserName" value="tourist_jp" /></body></html>""")
              case Some("no-avatar") =>
                Ok("""<html><body><input id="ui.UserName" value="plain_user" /></body></html>""")
              case _ =>
                Ok("""<html><body><input id="ui.UserName" value="" /></body></html>""")
            }
          case GET -> Root / "users" / "tourist_jp" =>
            Ok("""<html><body><img class="avatar" src="https://img.atcoder.jp/assets/icon/avatar.png" /></body></html>""")
          case GET -> Root / "users" / "plain_user" =>
            Ok("""<html><body><div class="profile">No avatar</div></body></html>""")
        }

        for {
          store <- CookieStore.inMemory(
            Map(CodeDojo.AtCoder.domain -> List(new HttpCookie("case", "with-avatar")))
          )
          api            = AtCoderApi(Client.fromHttpApp(routes.orNotFound), store, fastPoll)
          withAvatar    <- api.getUserInfo
          _             <- store.updateCookiesForHost(CodeDojo.AtCoder.domain, List(new HttpCookie("case", "no-avatar")))
          withoutAvatar <- api.getUserInfo
          _             <- store.clearCookiesForHost(CodeDojo.AtCoder.domain)
          missing       <- api.getUserInfo.attempt
        } yield {
          withAvatar shouldBe AtCoderUserInfo("tourist_jp", "https://img.atcoder.jp/assets/icon/avatar.png")
          withoutAvatar shouldBe AtCoderUserInfo("plain_user", "")
          missing.left.toOption.value shouldBe ApiError.NotFound(CodeDojo.AtCoder, "User info not found")
        }
      }
    }

    "problemset metadata JSON endpoints" - {
      "decodes problems, contests, and difficulty models from kenkoooo JSON fixtures" in {
        val problemsJson =
          """[
            |  {
            |    "id": "abc350_a",
            |    "contest_id": "abc350",
            |    "problem_index": "A",
            |    "name": "Past ABCs",
            |    "title": "A. Past ABCs",
            |    "shortest_submission_id": 52500001,
            |    "shortest_contest_id": "abc350",
            |    "shortest_user_id": "golf",
            |    "fastest_submission_id": 52500002,
            |    "fastest_contest_id": "abc350",
            |    "fastest_user_id": "speed",
            |    "first_submission_id": 52500003,
            |    "first_contest_id": "abc350",
            |    "first_user_id": "first",
            |    "solver_count": 12345
            |  }
            |]""".stripMargin

        val contestsJson =
          """[
            |  {
            |    "id": "abc350",
            |    "start_epoch_second": 1713614400,
            |    "duration_second": 6000,
            |    "title": "AtCoder Beginner Contest 350",
            |    "rate_change": " ~ 1999"
            |  }
            |]""".stripMargin

        val modelsJson =
          """{
            |  "abc350_a": { "slope": 0.01, "difficulty": 42 },
            |  "abc350_g": { "slope": 0.02 }
            |}""".stripMargin

        val routes = HttpRoutes.of[IO] {
          case GET -> Root / "atcoder" / "resources" / "merged-problems.json" =>
            Ok(problemsJson, `Content-Type`(MediaType.application.json))
          case GET -> Root / "atcoder" / "resources" / "contests.json" =>
            Ok(contestsJson, `Content-Type`(MediaType.application.json))
          case GET -> Root / "atcoder" / "resources" / "problem-models.json" =>
            Ok(modelsJson, `Content-Type`(MediaType.application.json))
        }

        for {
          manager      <- HttpClientManager.inMemory(routes.orNotFound)
          api           = AtCoderApi(manager, fastPoll)
          problems     <- api.getAllProblems
          contests     <- api.getAllContests
          difficulties <- api.getAllProblemDifficulty
        } yield {
          problems shouldBe List(
            AtCoderProblem(
              id = "abc350_a",
              contestId = "abc350",
              problemIndex = "A",
              name = "Past ABCs",
              title = "A. Past ABCs",
              shortestSubmissionId = Some(52500001L),
              shortestContestId = Some("abc350"),
              shortestUserId = Some("golf"),
              fastestSubmissionId = Some(52500002L),
              fastestContestId = Some("abc350"),
              fastestUserId = Some("speed"),
              firstSubmissionId = Some(52500003L),
              firstContestId = Some("abc350"),
              firstUserId = Some("first"),
              solverCount = Some(12345)
            )
          )
          contests shouldBe List(
            AtCoderContest(
              id = "abc350",
              startEpochSecond = Some(1713614400L),
              durationSecond = Some(6000L),
              title = "AtCoder Beginner Contest 350",
              rateChange = Some(" ~ 1999")
            )
          )
          difficulties shouldBe Map("abc350_a" -> 42, "abc350_g" -> 0)
        }
      }

      "returns empty difficulty map when problem-models payload is malformed JSON" in {
        val routes = HttpRoutes.of[IO] {
          case GET -> Root / "atcoder" / "resources" / "problem-models.json" =>
            Ok("not-valid-json")
        }

        for {
          manager      <- HttpClientManager.inMemory(routes.orNotFound)
          difficulties <- AtCoderApi(manager, fastPoll).getAllProblemDifficulty
        } yield {
          difficulties shouldBe empty
        }
      }
    }

    "challenge HTML parsing" - {
      "extracts description HTML, supported languages, and both PRE and DIV-preceded Japanese sample test cases" in {
        val taskHtml =
          """<!DOCTYPE html>
            |<html>
            |<body>
            |<div id="main-container">
            |  <div class="row">
            |    <div id="contest-nav-tabs">Nav</div>
            |    <div class="col-sm-12">
            |      <span class="h2">A - Past ABCs</span>
            |      <div id="task-statement">
            |        <span class="lang-ja">
            |          <section>
            |            <h3>問題文</h3>
            |            <p>文字列 <var>S</var> が与えられます。</p>
            |          </section>
            |          <section>
            |            <h3>入力例 1</h3>
            |            <pre>
            |ABC349
            |            </pre>
            |          </section>
            |          <section>
            |            <h3>出力例 1</h3>
            |            <pre>
            |Yes
            |            </pre>
            |          </section>
            |          <section>
            |            <h3>入力例 2</h3>
            |            <div class="div-btn-copy"><span class="btn-copy">Copy</span></div>
            |            <pre>ABC316</pre>
            |          </section>
            |          <section>
            |            <h3>出力例 2</h3>
            |            <div class="div-btn-copy"><span class="btn-copy">Copy</span></div>
            |            <pre>No</pre>
            |          </section>
            |        </span>
            |      </div>
            |      <form>
            |        <select name="data.LanguageId">
            |          <option value=""></option>
            |          <option value="5001">C++ 20 (gcc 12.2)</option>
            |          <option value="5005">Java (OpenJDK 17)</option>
            |          <option value="5055">Python (CPython 3.11.4)</option>
            |          <option value="999999">Unknown Lang</option>
            |        </select>
            |      </form>
            |    </div>
            |  </div>
            |</div>
            |</body>
            |</html>""".stripMargin

        val routes = HttpRoutes.of[IO] {
          case GET -> Root / "contests" / "abc350" / "tasks" / "abc350_a" =>
            Ok(taskHtml)
          case GET -> Root / "contests" / "abc350" / "tasks" / "missing" =>
            Ok("""<html><body><div id="main-container"><div class="row"><div>Only nav</div></div></div></body></html>""")
        }

        for {
          manager <- HttpClientManager.inMemory(routes.orNotFound)
          api      = AtCoderApi(manager, fastPoll)
          parsed  <- api.getChallengeData("abc350", "abc350_a")
          missing <- api.getChallengeData("abc350", "missing")
        } yield {
          val data = parsed.value
          data.contestId shouldBe "abc350"
          data.problemId shouldBe "abc350_a"
          data.description should include("A - Past ABCs")
          data.description should include("文字列 <var>S</var> が与えられます。")
          data.supportedLanguages shouldBe Set(
            (Language.Cpp, LanguageVersion.SpecificVersion("20(GCC 12.2)")),
            (Language.Java, LanguageVersion.SpecificVersion("17")),
            (Language.Python, LanguageVersion.SpecificVersion("3.11.4(CPython)"))
          )
          data.testCases.map(tc => (tc.input, tc.expectedOutput)) shouldBe List(
            ("ABC349", "Yes"),
            ("ABC316", "No")
          )
          missing shouldBe None
        }
      }
    }

    "submission and verdict polling streams" - {
      "submits form, follows 302 redirect with cookies, retries transient 503, and streams Processing -> Success" in {
        for {
          submittedFormRef <- Ref.of[IO, Map[String, String]](Map.empty)
          pollCountRef     <- Ref.of[IO, Int](0)
          routes = HttpRoutes.of[IO] {
            case req @ POST -> Root / "contests" / "abc350" / "submit" =>
              req.as[UrlForm].flatMap { form =>
                val fields = form.values.view.mapValues(_.headOption.getOrElse("")).toMap
                submittedFormRef.set(fields) *>
                  Found(Location(uri"/contests/abc350/submissions/me"))
                    .map(_.addCookie(ResponseCookie("REVEL_SESSION", "refreshed-atcoder")))
              }
            case req @ GET -> Root / "contests" / "abc350" / "submissions" / "me" =>
              val cookieVal = req.cookies.find(_.name == "REVEL_SESSION").map(_.content).getOrElse("")
              if cookieVal == "refreshed-atcoder" then
                Ok("""<html><body><table><tr><td class="submission-score" data-id="52599999">0</td></tr></table></body></html>""")
              else Forbidden("missing refreshed cookie")
            case GET -> Root / "contests" / "abc350" / "submissions" / "52599999" =>
              pollCountRef.modify(n => (n + 1, n + 1)).flatMap {
                case 1 =>
                  Ok("""<html><body><table><tr><td id="judge-status"><span title="Waiting for Judge">WJ</span></td></tr></table></body></html>""")
                case 2 =>
                  Ok("""<html><body><table><tr><td id="judge-status"><span title="Judging">3/10</span></td></tr></table></body></html>""")
                case 3 =>
                  ServiceUnavailable("busy")
                case _ =>
                  Ok("""<html><body><table><tr><td id="judge-status"><span title="Accepted">AC</span></td></tr></table></body></html>""")
              }
          }
          store <- CookieStore.inMemory(
            Map(CodeDojo.AtCoder.domain -> List(new HttpCookie("REVEL_SESSION", "initial-session")))
          )
          api = AtCoderApi(Client.fromHttpApp(routes.orNotFound), store, fastPoll)
          responses <- api
            .submitAnswer(
              contestId = "abc350",
              problemId = "abc350_a",
              languageId = "5001",
              code = "int main() { return 0; }",
              getCSRFAndTurnstile = IO.pure(("csrf-123", "turnstile-456"))
            )
            .compile
            .toList
          submittedForm <- submittedFormRef.get
          pollCount     <- pollCountRef.get
        } yield {
          submittedForm shouldBe Map(
            "data.TaskScreenName"   -> "abc350_a",
            "data.LanguageId"       -> "5001",
            "sourceCode"            -> "int main() { return 0; }",
            "csrf_token"            -> "csrf-123",
            "cf-turnstile-response" -> "turnstile-456"
          )
          pollCount shouldBe 4
          responses shouldBe List(
            AtCoderSubmissionResponse("52599999", "abc350", 0, SubmissionResult.Processing, ""),
            AtCoderSubmissionResponse("52599999", "abc350", 0, SubmissionResult.Processing, ""),
            AtCoderSubmissionResponse("52599999", "abc350", 0, SubmissionResult.Processing, ""),
            AtCoderSubmissionResponse("52599999", "abc350", 0, SubmissionResult.Success, "")
          )
        }
      }

      "extracts compiler diagnostics from the last <pre> block on CompilationError and maps verdict codes accurately" in {
        val verdictFixtures: List[(String, String, SubmissionResult, String)] = List(
          ("Compilation Error", "CE", SubmissionResult.CompilationError, "Main.cpp:2:1: error: expected ';'"),
          ("Wrong Answer", "WA", SubmissionResult.Failure, ""),
          ("Time Limit Exceeded", "TLE", SubmissionResult.Timeout, ""),
          ("Memory Limit Exceeded", "MLE", SubmissionResult.MemoryLimitExceeded, ""),
          ("Runtime Error", "RE", SubmissionResult.RuntimeError, ""),
          ("Output Limit Exceeded", "OLE", SubmissionResult.OutputLimitExceeded, ""),
          ("Internal Error", "IE", SubmissionResult.InternalError, "")
        )

        val routes = HttpRoutes.of[IO] {
          case req @ POST -> Root / "contests" / "abc350" / "submit" =>
            req.as[UrlForm].flatMap { form =>
              val subId = form.getFirstOrElse("sourceCode", "0")
              Ok(s"""<html><body><table><tr><td class="submission-score" data-id="$subId">0</td></tr></table></body></html>""")
            }
          case GET -> Root / "contests" / "abc350" / "submissions" / subId =>
            val idx                       = subId.toInt
            val (title, text, _, errText) = verdictFixtures(idx)
            val preSection =
              if errText.nonEmpty then s"<pre>source code</pre><pre>$errText</pre>" else "<pre>source code</pre>"
            Ok(s"""<html><body><table><tr><td id="judge-status"><span title="$title">$text</span></td></tr></table>$preSection</body></html>""")
        }

        for {
          manager <- HttpClientManager.inMemory(routes.orNotFound)
          api      = AtCoderApi(manager, fastPoll)
          finalVerdicts <- verdictFixtures.zipWithIndex.foldLeft(IO.pure(List.empty[AtCoderSubmissionResponse])) {
            case (accIO, (_, idx)) =>
              for {
                acc <- accIO
                streamed <- api
                  .submitAnswer("abc350", "abc350_a", "5001", idx.toString, IO.pure(("c", "t")))
                  .compile
                  .toList
              } yield acc :+ streamed.last
          }
        } yield {
          finalVerdicts.zip(verdictFixtures).foreach { case (actual, (_, _, expectedResult, expectedMsg)) =>
            actual.result shouldBe expectedResult
            actual.message shouldBe expectedMsg
          }
          succeed
        }
      }

      "fails with ApiError.BadRequest when AtCoder returns an alert banner" in {
        val routes = HttpRoutes.of[IO] { case POST -> Root / "contests" / "abc350" / "submit" =>
          Ok("""<html><body><div role="alert">Please wait 5 seconds before submitting again.</div></body></html>""")
        }

        for {
          manager <- HttpClientManager.inMemory(routes.orNotFound)
          result <- AtCoderApi(manager, fastPoll)
            .submitAnswer("abc350", "abc350_a", "5001", "code", IO.pure(("c", "t")))
            .compile
            .toList
            .attempt
        } yield {
          result.left.toOption.value shouldBe ApiError.BadRequest(
            CodeDojo.AtCoder,
            "Please wait 5 seconds before submitting again."
          )
        }
      }
    }
  }
}
