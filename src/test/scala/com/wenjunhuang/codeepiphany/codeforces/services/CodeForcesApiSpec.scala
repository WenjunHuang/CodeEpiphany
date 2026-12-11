package com.wenjunhuang.codeepiphany.codeforces.services

import cats.effect.{ IO, Ref }
import cats.effect.testing.scalatest.AsyncIOSpec
import cats.syntax.all.*
import com.wenjunhuang.codeepiphany.codeforces.models.{ CodeForcesProblem, CodeForcesProblemStatistics, CodeForcesUserInfo }
import com.wenjunhuang.codeepiphany.model.{ ApiError, CodeDojo, Language, LanguageVersion, SubmissionResult }
import com.wenjunhuang.codeepiphany.services.http.{ CookieStore, HttpClientManager }
import java.net.HttpCookie
import java.time.LocalDateTime
import org.http4s.{ HttpRoutes, MediaType, ResponseCookie, UrlForm }
import org.http4s.client.Client
import org.http4s.dsl.io.*
import org.http4s.headers.{ `Content-Type`, Location, Referer }
import org.http4s.implicits.*
import org.scalatest.OptionValues
import org.scalatest.freespec.AsyncFreeSpec
import org.scalatest.matchers.should.Matchers
import org.typelevel.ci.CIString

import scala.concurrent.duration.*

class CodeForcesApiSpec extends AsyncFreeSpec with AsyncIOSpec with Matchers with OptionValues {

  private val fastPoll: FiniteDuration = 1.millis

  "CodeForcesApi" - {

    "authentication and user info" - {
      "checkLogin inspects div.userbox with injected cookies and returns false when unauthenticated or erroring" in {
        val routes = HttpRoutes.of[IO] { case req @ GET -> Root / "settings" / "general" =>
          req.cookies.find(_.name == "X-User").map(_.content) match {
            case Some("tourist") =>
              Ok("""<html><body><div class="userbox">Signed in</div></body></html>""")
            case Some("blocked") =>
              Forbidden("cloudflare")
            case _ =>
              Ok("""<html><body><div class="login-box">Sign in</div></body></html>""")
          }
        }

        for {
          store <- CookieStore.inMemory(
            Map(CodeDojo.CodeForces.domain -> List(new HttpCookie("X-User", "tourist")))
          )
          api        = CodeForcesApi(Client.fromHttpApp(routes.orNotFound), store, fastPoll)
          loggedIn  <- api.checkLogin()
          _         <- store.clearCookiesForHost(CodeDojo.CodeForces.domain)
          loggedOut <- api.checkLogin()
          _         <- store.updateCookiesForHost(CodeDojo.CodeForces.domain, List(new HttpCookie("X-User", "blocked")))
          blocked   <- api.checkLogin()
        } yield {
          loggedIn shouldBe true
          loggedOut shouldBe false
          blocked shouldBe false
        }
      }

      "getUserInfo extracts username and avatar from personal-sidebar and raises NotFound when absent" in {
        val routes = HttpRoutes.of[IO] { case req @ GET -> Root / "settings" / "general" =>
          if req.cookies.exists(_.name == "X-User") then
            Ok(
              """<html><body>
                |<div class="personal-sidebar">
                |  <div class="avatar">
                |    <a href="/profile/tourist"><img src="https://userpic.codeforces.org/422/title/avatar.jpg" /></a>
                |    <a href="/profile/tourist">tourist</a>
                |  </div>
                |</div>
                |</body></html>""".stripMargin
            )
          else Ok("""<html><body><div>Not signed in</div></body></html>""")
        }

        for {
          store <- CookieStore.inMemory(
            Map(CodeDojo.CodeForces.domain -> List(new HttpCookie("X-User", "tourist")))
          )
          api      = CodeForcesApi(Client.fromHttpApp(routes.orNotFound), store, fastPoll)
          info    <- api.getUserInfo
          _       <- store.clearCookiesForHost(CodeDojo.CodeForces.domain)
          missing <- api.getUserInfo.attempt
        } yield {
          info shouldBe CodeForcesUserInfo("tourist", "https://userpic.codeforces.org/422/title/avatar.jpg")
          missing.left.toOption.value shouldBe ApiError.NotFound(CodeDojo.CodeForces, "User info not found")
        }
      }
    }

    "problemsets and tags" - {
      "getAllProblemSets combines standard and acmsguru problemsets and normalizes acmsguru contestId to 99999" in {
        val standardJson =
          """{
            |  "status": "OK",
            |  "result": {
            |    "problems": [
            |      {
            |        "contestId": 2063,
            |        "index": "A",
            |        "name": "Minimal Coprime",
            |        "type": "PROGRAMMING",
            |        "points": 500.0,
            |        "rating": 800,
            |        "tags": ["math", "number theory"]
            |      }
            |    ],
            |    "problemStatistics": [
            |      { "contestId": 2063, "index": "A", "solvedCount": 25000 }
            |    ]
            |  }
            |}""".stripMargin

        val acmsguruJson =
          """{
            |  "status": "OK",
            |  "result": {
            |    "problems": [
            |      {
            |        "problemsetName": "acmsguru",
            |        "index": "100",
            |        "name": "A+B",
            |        "type": "PROGRAMMING",
            |        "tags": ["*special"]
            |      }
            |    ],
            |    "problemStatistics": [
            |      { "index": "100", "solvedCount": 51234 }
            |    ]
            |  }
            |}""".stripMargin

        val routes = HttpRoutes.of[IO] { case req @ GET -> Root / "api" / "problemset.problems" =>
          req.uri.query.params.get("problemsetName") match {
            case Some("acmsguru") => Ok(acmsguruJson, `Content-Type`(MediaType.application.json))
            case _                => Ok(standardJson, `Content-Type`(MediaType.application.json))
          }
        }

        for {
          manager  <- HttpClientManager.inMemory(routes.orNotFound)
          problems <- CodeForcesApi(manager, fastPoll).getAllProblemSets
        } yield {
          problems shouldBe List(
            (
              CodeForcesProblem(
                contestId = Some(2063L),
                problemsetName = None,
                index = "A",
                name = "Minimal Coprime",
                `type` = "PROGRAMMING",
                points = Some(500.0f),
                rating = Some(800),
                tags = List("math", "number theory")
              ),
              CodeForcesProblemStatistics(Some(2063L), "A", 25000)
            ),
            (
              CodeForcesProblem(
                contestId = Some(99999L),
                problemsetName = Some("acmsguru"),
                index = "100",
                name = "A+B",
                `type` = "PROGRAMMING",
                points = None,
                rating = None,
                tags = List("*special")
              ),
              CodeForcesProblemStatistics(None, "100", 51234)
            )
          )
        }
      }

      "getProblemTags extracts non-empty tag options and excludes combine-tags-by-or" in {
        val html =
          """<html><body>
            |<label class="_FilterByTagsFrame_addTagLabel">
            |  <select>
            |    <option value=""></option>
            |    <option value="combine-tags-by-or">*combine tags by OR</option>
            |    <option value="dp">dp</option>
            |    <option value="graphs">graphs</option>
            |    <option value="two pointers">two pointers</option>
            |  </select>
            |</label>
            |</body></html>""".stripMargin

        val routes = HttpRoutes.of[IO] { case GET -> Root / "problemset" =>
          Ok(html)
        }

        for {
          manager <- HttpClientManager.inMemory(routes.orNotFound)
          tags    <- CodeForcesApi(manager, fastPoll).getProblemTags
        } yield {
          tags shouldBe List("dp", "graphs", "two pointers")
        }
      }
    }

    "challenge HTML parsing" - {
      "parses standard and named problemsets, supported languages, .test-example-line blocks, and <br>-delimited blocks" in {
        val standardProblemHtml =
          """<html><body>
            |<div id="pageContent">
            |  <div class="ttypography">
            |    <div class="problem-statement">
            |      <div class="title">F2. Counting Is Not Fun</div>
            |      <div class="sample-tests">
            |        <div class="sample-test">
            |          <div class="input"><pre><div class="test-example-line test-example-line-even">2</div><div class="test-example-line test-example-line-odd">1 &lt; 2 &amp; 3</div></pre></div>
            |          <div class="output"><pre>YES<br>NO &gt; 0</pre></div>
            |        </div>
            |      </div>
            |    </div>
            |  </div>
            |  <select name="programTypeId">
            |    <option value=""></option>
            |    <option value="89">GNU G++20 13.2 (64 bit, winlibs)</option>
            |    <option value="87">Java 21 64bit</option>
            |    <option value="31">Python 3.8.10</option>
            |    <option value="9999">Unsupported</option>
            |  </select>
            |</div>
            |</body></html>""".stripMargin

        val acmsguruHtml =
          """<html><body>
            |<div id="pageContent">
            |  <div class="ttypography">
            |    <p>Compute A + B</p>
            |    <div class="input"><pre>1 2</pre></div>
            |    <div class="output"><pre>3</pre></div>
            |  </div>
            |  <select name="programTypeId">
            |    <option value="54">GNU G++17 7.3.0</option>
            |  </select>
            |</div>
            |</body></html>""".stripMargin

        val routes = HttpRoutes.of[IO] {
          case GET -> Root / "problemset" / "problem" / "2063" / "F2" =>
            Ok(standardProblemHtml)
          case GET -> Root / "problemsets" / "acmsguru" / "problem" / "99999" / "100" =>
            Ok(acmsguruHtml)
          case GET -> Root / "problemset" / "problem" / "9999" / "Z" =>
            Ok("""<html><body><div id="pageContent"><div>Not found</div></div></body></html>""")
        }

        for {
          manager  <- HttpClientManager.inMemory(routes.orNotFound)
          api       = CodeForcesApi(manager, fastPoll)
          std      <- api.getChallengeData(None, 2063L, "F2")
          guru     <- api.getChallengeData(Some("acmsguru"), 99999L, "100")
          missing  <- api.getChallengeData(None, 9999L, "Z")
        } yield {
          val stdData = std.value
          stdData.contestId shouldBe 2063L
          stdData.index shouldBe "F2"
          stdData.description should include("F2. Counting Is Not Fun")
          stdData.supportedLanguages shouldBe Set(
            (Language.Cpp, LanguageVersion.SpecificVersion("20(GCC 13.2)")),
            (Language.Java, LanguageVersion.SpecificVersion("21(64bit)")),
            (Language.Python, LanguageVersion.SpecificVersion("3.8.10"))
          )
          stdData.testCases.map(tc => (tc.input, tc.expectedOutput)) shouldBe List(
            ("2\n1 < 2 & 3", "YES\nNO > 0")
          )

          val guruData = guru.value
          guruData.contestId shouldBe 99999L
          guruData.index shouldBe "100"
          guruData.description should include("Compute A + B")
          guruData.supportedLanguages shouldBe Set((Language.Cpp, LanguageVersion.SpecificVersion("17(GCC 7.3.0)")))
          guruData.testCases.map(tc => (tc.input, tc.expectedOutput)) shouldBe List(("1 2", "3"))

          missing shouldBe None
        }
      }
    }

    "submission and verdict polling streams" - {
      "submits solution, follows 302 status redirect, retries polling errors, and streams Processing -> Accepted" in {
        for {
          submittedFormRef <- Ref.of[IO, Map[String, String]](Map.empty)
          pollHeadersRef   <- Ref.of[IO, Option[(String, String, String)]](None)
          pollCountRef     <- Ref.of[IO, Int](0)
          routes = HttpRoutes.of[IO] {
            case req @ POST -> Root / "problemset" / "submit" =>
              req.as[UrlForm].flatMap { form =>
                val fields = form.values.view.mapValues(_.headOption.getOrElse("")).toMap
                submittedFormRef.set(fields) *>
                  Found(Location(uri"/problemset/status?my=on"))
                    .map(_.addCookie(ResponseCookie("JSESSIONID", "cf-session-2")))
              }
            case req @ GET -> Root / "problemset" / "status" =>
              if req.cookies.exists(c => c.name == "JSESSIONID" && c.content == "cf-session-2") then
                Ok(
                  """<html><body>
                    |<div class="datatable">
                    |  <table>
                    |    <tr data-submission-id="305123456">
                    |      <td>305123456</td>
                    |      <td>Feb/16/2025 14:30</td>
                    |      <td>tourist</td>
                    |      <td>2063A - Minimal Coprime</td>
                    |      <td>GNU C++20</td>
                    |      <td>In queue</td>
                    |      <td>0 ms</td>
                    |      <td>0 KB</td>
                    |    </tr>
                    |  </table>
                    |</div>
                    |</body></html>""".stripMargin
                )
              else Forbidden("missing session")
            case req @ POST -> Root / "data" / "submitSource" =>
              val csrfHdr = req.headers.get(CIString("x-csrf-token")).map(_.head.value).getOrElse("")
              val referer = req.headers.get[Referer].map(_.uri.renderString).getOrElse("")
              val rv      = req.uri.query.params.getOrElse("rv", "")
              pollHeadersRef.set(Some((csrfHdr, referer, rv))) *>
                pollCountRef.modify(n => (n + 1, n + 1)).flatMap {
                  case 1 =>
                    Ok("""{"verdict": "Running on test 1"}""", `Content-Type`(MediaType.application.json))
                  case 2 =>
                    InternalServerError("transient error")
                  case _ =>
                    Ok("""{"verdict": "<span class='verdict-accepted'>Accepted</span>"}""", `Content-Type`(MediaType.application.json))
                }
          }
          store <- CookieStore.inMemory
          api    = CodeForcesApi(Client.fromHttpApp(routes.orNotFound), store, fastPoll)
          streamed <- api
            .submitAnswer(
              contestId = 2063L,
              index = "A",
              problemsetName = None,
              programTypeId = "89",
              code = "int main() {}",
              getCSRFAndTurnstile = IO.pure(("cf-csrf", "cf-turnstile", "ftaa-val", "bfaa-val"))
            )
            .compile
            .toList
          submittedForm <- submittedFormRef.get
          pollHeaders   <- pollHeadersRef.get
          pollCount     <- pollCountRef.get
        } yield {
          submittedForm.get("csrf_token") shouldBe Some("cf-csrf")
          submittedForm.get("turnstileToken") shouldBe Some("cf-turnstile")
          submittedForm.get("cf-turnstile-response") shouldBe Some("cf-turnstile")
          submittedForm.get("ftaa") shouldBe Some("ftaa-val")
          submittedForm.get("bfaa") shouldBe Some("bfaa-val")
          submittedForm.get("contestId") shouldBe Some("2063")
          submittedForm.get("submittedProblemIndex") shouldBe Some("A")
          submittedForm.get("programTypeId") shouldBe Some("89")
          submittedForm.get("source") shouldBe Some("int main() {}")

          val (csrfHdr, referer, rv) = pollHeaders.value
          csrfHdr shouldBe "cf-csrf"
          referer shouldBe "https://codeforces.com/contest/2063A/my"
          rv.length shouldBe 9

          pollCount shouldBe 3
          streamed should have size 3
          streamed.head.submissionId shouldBe 305123456L
          streamed.head.when shouldBe LocalDateTime.of(2025, 2, 16, 14, 30)
          streamed.head.who shouldBe "tourist"
          streamed.head.problemContestIdIndex shouldBe "2063A"
          streamed.head.problemName shouldBe "Minimal Coprime"
          streamed.map(_.result) shouldBe List(
            SubmissionResult.Processing,
            SubmissionResult.Processing,
            SubmissionResult.Success
          )
        }
      }

      "maps non-accepted verdicts with checkerStdoutAndStderr#1 and falls back to localized result label when absent" in {
        val cases: List[(String, Option[String], SubmissionResult)] = List(
          ("Wrong answer on test 3", Some("expected 42, found 41"), SubmissionResult.Failure),
          ("Wrong answer on test 1", None, SubmissionResult.Failure),
          ("Compilation error", Some("error: 'x' was not declared"), SubmissionResult.CompilationError),
          ("Time limit exceeded on test 5", None, SubmissionResult.Timeout),
          ("Runtime error on test 2", Some("exit code 139"), SubmissionResult.RuntimeError)
        )

        val routes = HttpRoutes.of[IO] {
          case req @ POST -> Root / "problemsets" / "acmsguru" / "submit" =>
            req.as[UrlForm].flatMap { form =>
              val id = form.getFirstOrElse("source", "0")
              Ok(
                s"""<html><body>
                   |<div class="shiftUp"><span class="error" style="display:none">ignored hidden error</span></div>
                   |<div class="datatable"><table>
                   |  <tr data-submission-id="$id">
                   |    <td>$id</td><td>Feb/16/2025 15:00</td><td>user</td>
                   |    <td>99999 - A+B</td><td>G++20</td><td>In queue</td><td>0 ms</td><td>0 KB</td>
                   |  </tr>
                   |</table></div></body></html>""".stripMargin
              )
            }
          case req @ POST -> Root / "data" / "submitSource" =>
            req.as[UrlForm].flatMap { form =>
              val idx                          = form.getFirstOrElse("submissionId", "0").toInt
              val (verdict, maybeDetail, _)    = cases(idx)
              val detailField = maybeDetail.map(d => s""","checkerStdoutAndStderr#1":"$d"""").getOrElse("")
              Ok(s"""{"verdict":"$verdict"$detailField}""", `Content-Type`(MediaType.application.json))
            }
        }

        for {
          manager <- HttpClientManager.inMemory(routes.orNotFound)
          api      = CodeForcesApi(manager, fastPoll)
          results <- cases.zipWithIndex.foldLeft(IO.pure(List.empty[(SubmissionResult, String)])) {
            case (accIO, (_, idx)) =>
              for {
                acc <- accIO
                emitted <- api
                  .submitAnswer(99999L, "100", Some("acmsguru"), "89", idx.toString, IO.pure(("c", "t", "f", "b")))
                  .compile
                  .toList
              } yield acc :+ (emitted.last.result, emitted.last.message)
          }
        } yield {
          results.zip(cases).foreach { case ((actualResult, actualMsg), (_, maybeDetail, expectedResult)) =>
            actualResult shouldBe expectedResult
            actualMsg shouldBe maybeDetail.getOrElse(expectedResult.show)
          }
          succeed
        }
      }

      "fails with ApiError.BadRequest when visible submission error banner is returned" in {
        val routes = HttpRoutes.of[IO] { case POST -> Root / "problemset" / "submit" =>
          Ok("""<html><body><div class="shiftUp"><span class="error">You have submitted exactly the same code before</span></div></body></html>""")
        }

        for {
          manager <- HttpClientManager.inMemory(routes.orNotFound)
          result <- CodeForcesApi(manager, fastPoll)
            .submitAnswer(2063L, "A", None, "89", "code", IO.pure(("c", "t", "f", "b")))
            .compile
            .toList
            .attempt
        } yield {
          result.left.toOption.value shouldBe ApiError.BadRequest(
            CodeDojo.CodeForces,
            "You have submitted exactly the same code before"
          )
        }
      }
    }
  }
}
