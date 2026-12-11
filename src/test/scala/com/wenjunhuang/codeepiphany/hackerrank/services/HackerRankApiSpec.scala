package com.wenjunhuang.codeepiphany.hackerrank.services

import cats.effect.{ IO, Ref }
import cats.effect.testing.scalatest.AsyncIOSpec
import com.wenjunhuang.codeepiphany.hackerrank.models.*
import com.wenjunhuang.codeepiphany.model.*
import com.wenjunhuang.codeepiphany.services.http.{ CookieStore, HttpClientManager }
import io.circe.Json
import io.circe.syntax.*
import java.net.HttpCookie
import org.http4s.{ HttpRoutes, MediaType, Response, ResponseCookie, Status, Uri }
import org.http4s.circe.jsonDecoder
import org.http4s.client.Client
import org.http4s.dsl.io.*
import org.http4s.headers.{ `Content-Type`, Location }
import org.http4s.implicits.*
import org.scalatest.OptionValues
import org.scalatest.freespec.AsyncFreeSpec
import org.scalatest.matchers.should.Matchers
import org.typelevel.ci.CIString

import scala.concurrent.duration.*
import scala.io.Source
import scala.util.Using

class HackerRankApiSpec extends AsyncFreeSpec with AsyncIOSpec with Matchers with OptionValues {

  private val fastPoll: FiniteDuration = 1.millis

  private def okJson(body: String) =
    Ok(body, `Content-Type`(MediaType.application.json))

  private def loadResource(path: String): String =
    Using.resource(Source.fromResource(path, getClass.getClassLoader)(using scala.io.Codec.UTF8))(_.mkString)

  private def detailJson(
    id: Int = 23074,
    slug: String = "birthday-cake-candles",
    name: String = "Birthday Cake Candles",
    contestSlug: String = "master",
    bodyHtml: Option[String] = None,
    extraFields: Map[String, Json] = Map.empty
  ): Json = {
    val base = Map[String, Json](
      "id"              -> id.asJson,
      "slug"            -> slug.asJson,
      "name"            -> name.asJson,
      "bookmarked"      -> Some(false).asJson,
      "solved"          -> Some(true).asJson,
      "attempted"       -> Some(true).asJson,
      "contest_slug"    -> contestSlug.asJson,
      "user_score"      -> 10.0.asJson,
      "preview"         -> Some("Count tallest candles").asJson,
      "body_html"       -> bodyHtml.asJson,
      "difficulty"      -> 0.1.asJson,
      "difficulty_name" -> "Easy".asJson,
      "solved_score"    -> 10.0.asJson,
      "skill"           -> Some("Problem Solving (Basic)").asJson,
      "success_ratio"   -> 0.92.asJson,
      "total_count"     -> 100000.asJson,
      "solved_count"    -> 92000.asJson,
      "max_score"       -> 10.asJson
    )
    Json.fromFields(base ++ extraFields)
  }

  private def challengePageHtml(contestSlug: String, problemSlug: String, detail: Json, csrfToken: Option[String] = None): String = {
    val initialData = Json.obj(
      "community" -> Json.obj(
        "challenges" -> Json.obj(
          "challenge" -> Json.obj(
            s"$contestSlug/$problemSlug" -> Json.obj("detail" -> detail)
          )
        )
      )
    )
    val encoded  = Uri.encode(initialData.noSpaces)
    val csrfMeta = csrfToken.map(t => s"""<meta id="csrf-token" content="$t" />""").getOrElse("")
    s"""<!DOCTYPE html>
       |<html>
       |<head>$csrfMeta</head>
       |<body>
       |<script id="initialData" type="application/json">$encoded</script>
       |</body>
       |</html>""".stripMargin
  }

  "HackerRankApi" - {

    "authentication and initial dashboard data" - {
      "checkLogin normalizes www.hackerrank.com cookies via CookieStore and returns true only on 2xx responses" in {
        val routes = HttpRoutes.of[IO] {
          case req @ GET -> Root / "community" / "v1" / "promotion_slots" / "banner-dashboard" =>
            req.cookies.find(_.name == "remember_hacker_token").map(_.content) match {
              case Some("valid-token") => okJson("""{"slots":[]}""")
              case Some("expired")     => IO.pure(Response[IO](Status.Unauthorized))
              case _                   => Forbidden("anonymous")
            }
        }

        for {
          store <- CookieStore.inMemory(
            Map(CodeDojo.HackerRank.domain -> List(new HttpCookie("remember_hacker_token", "valid-token")))
          )
          api        = HackerRankApi(Client.fromHttpApp(routes.orNotFound), store, fastPoll)
          loggedIn  <- api.checkLogin()
          _         <- store.updateCookiesForHost(CodeDojo.HackerRank.domain, List(new HttpCookie("remember_hacker_token", "expired")))
          expired   <- api.checkLogin()
          _         <- store.clearCookiesForHost(CodeDojo.HackerRank.domain)
          loggedOut <- api.checkLogin()
        } yield {
          loggedIn shouldBe true
          expired shouldBe false
          loggedOut shouldBe false
        }
      }

      "getInitialData decodes URL-encoded __NEXT_DATA__ user profile and Master domains, and fails when script tag is absent" in {
        val nextDataJson =
          """{
            |  "props": {
            |    "pageProps": {
            |      "prefetchedData": {
            |        "profile": {
            |          "username": "hr_dev",
            |          "name": "Ada Lovelace",
            |          "avatar": "https://hrcdn.net/avatar.png"
            |        },
            |        "contest": {
            |          "categories": [
            |            {
            |              "id": 1,
            |              "name": "Algorithms",
            |              "slug": "algorithms",
            |              "children": [
            |                {"name": "Warmup", "slug": "warmup"},
            |                {"name": "Implementation", "slug": "implementation"},
            |                {"invalid": true}
            |              ]
            |            },
            |            {
            |              "name": "Incomplete Domain Without Id"
            |            }
            |          ]
            |        }
            |      }
            |    }
            |  }
            |}""".stripMargin

        for {
          validRef <- Ref.of[IO, Boolean](true)
          routes = HttpRoutes.of[IO] { case GET -> Root / "dashboard" =>
            validRef.get.flatMap {
              case true =>
                Ok(s"""<html><body><script id="__NEXT_DATA__">${Uri.encode(nextDataJson)}</script></body></html>""")
              case false =>
                Ok("""<html><body><div>No next data</div></body></html>""")
            }
          }
          manager           <- HttpClientManager.inMemory(routes.orNotFound)
          api                = HackerRankApi(manager, fastPoll)
          (user, domains)   <- api.getInitialData
          _                 <- validRef.set(false)
          missingScriptErr  <- api.getInitialData.attempt
        } yield {
          user shouldBe HackerRankUserInfo("hr_dev", "Ada Lovelace", "https://hrcdn.net/avatar.png")
          domains shouldBe List(
            HackerRankChallengeDomain(
              id = 1,
              name = "Algorithms",
              slug = "algorithms",
              contest = HackerRankContest.Master,
              subDomains = List(
                HackerRankChallengeSubdomain("Warmup", "warmup"),
                HackerRankChallengeSubdomain("Implementation", "implementation")
              )
            )
          )
          missingScriptErr.left.toOption.value shouldBe a[ApiError.InvalidContent]
        }
      }
    }

    "challenge detail and content scraping" - {
      "getChallengeDetail parses both Master and ProjectEuler initialData HTML and fails when initialData is absent" in {
        val masterHtml = challengePageHtml(
          "master",
          "birthday-cake-candles",
          detailJson(id = 23074, slug = "birthday-cake-candles", name = "Birthday Cake Candles", contestSlug = "master")
        )
        val eulerHtml = challengePageHtml(
          "projecteuler",
          "euler001",
          detailJson(id = 4001, slug = "euler001", name = "Multiples of 3 and 5", contestSlug = "projecteuler")
        )

        val routes = HttpRoutes.of[IO] {
          case GET -> Root / "challenges" / "birthday-cake-candles" / "problem" =>
            Ok(masterHtml)
          case GET -> Root / "contests" / "projecteuler" / "challenges" / "euler001" / "problem" =>
            Ok(eulerHtml)
          case GET -> Root / "challenges" / "broken" / "problem" =>
            Ok("""<html><body>No initialData here</body></html>""")
        }

        for {
          manager <- HttpClientManager.inMemory(routes.orNotFound)
          api      = HackerRankApi(manager, fastPoll)
          master  <- api.getChallengeDetail("birthday-cake-candles", HackerRankContest.Master)
          euler   <- api.getChallengeDetail("euler001", HackerRankContest.ProjectEuler)
          broken  <- api.getChallengeDetail("broken", HackerRankContest.Master).attempt
        } yield {
          master.id shouldBe 23074
          master.slug shouldBe "birthday-cake-candles"
          master.contestSlug shouldBe "master"

          euler.id shouldBe 4001
          euler.slug shouldBe "euler001"
          euler.contestSlug shouldBe "projecteuler"

          broken.left.toOption.value shouldBe ApiError.InvalidContent(
            CodeDojo.HackerRank,
            "can not find script[id=initialData] element in html"
          )
        }
      }

      "getChallengeContent extracts language templates and sample test cases from both primary and fallback HTML layouts" in {
        val primaryBodyHtml =
          """<div class="challenge-body-html">
            |  <div class="challenge_sample_input"><pre>4
            |3 2 1 3</pre></div>
            |  <div class="challenge_sample_output"><pre>2</pre></div>
            |</div>""".stripMargin

        val fallbackBodyHtml =
          """<div class="challenge-body-html">
            |  <p>Sample 1</p>
            |  <pre>2
            |10
            |100</pre>
            |  <pre>23
            |2318</pre>
            |</div>""".stripMargin

        val primaryDetail = detailJson(
          id = 23074,
          slug = "birthday-cake-candles",
          bodyHtml = Some(primaryBodyHtml),
          extraFields = Map(
            "java15_template_head" -> "import java.util.*;".asJson,
            "java15_template"      -> "class Result { }".asJson,
            "java15_template_tail" -> "public class Solution { }".asJson,
            "python3_template"     -> "def solve(): pass".asJson,
            "cpp_template"         -> "int main() { return 0; }".asJson
          )
        )
        val fallbackDetail = detailJson(
          id = 4001,
          slug = "euler001",
          name = "Multiples of 3 and 5",
          contestSlug = "projecteuler",
          bodyHtml = Some(fallbackBodyHtml),
          extraFields = Map("python3_template" -> "print(23)".asJson)
        )

        val routes = HttpRoutes.of[IO] {
          case GET -> Root / "challenges" / "birthday-cake-candles" / "problem" =>
            Ok(challengePageHtml("master", "birthday-cake-candles", primaryDetail))
          case GET -> Root / "contests" / "projecteuler" / "challenges" / "euler001" / "problem" =>
            Ok(challengePageHtml("projecteuler", "euler001", fallbackDetail))
        }

        for {
          manager  <- HttpClientManager.inMemory(routes.orNotFound)
          api       = HackerRankApi(manager, fastPoll)
          primary  <- api.getChallengeContent("birthday-cake-candles", HackerRankContest.Master)
          fallback <- api.getChallengeContent("euler001", HackerRankContest.ProjectEuler)
        } yield {
          primary.codeTemplates should contain key (Language.Java, LanguageVersion.SpecificVersion("15"))
          primary.codeTemplates((Language.Java, LanguageVersion.SpecificVersion("15"))) shouldBe
            HackerRankLanguageTemplate("import java.util.*;", "class Result { }", "public class Solution { }")
          primary.codeTemplates((Language.Python, LanguageVersion.SpecificVersion("3"))) shouldBe
            HackerRankLanguageTemplate("", "def solve(): pass", "")
          primary.codeTemplates((Language.Cpp, LanguageVersion.AnyVersion)) shouldBe
            HackerRankLanguageTemplate("", "int main() { return 0; }", "")
          primary.testCases.map(tc => (tc.input, tc.expectedOutput)) shouldBe List(("4\n3 2 1 3", "2"))

          fallback.testCases.map(tc => (tc.input, tc.expectedOutput)) shouldBe List(("2\n10\n100", "23\n2318"))
        }
      }
    }

    "challenge search and keyword search" - {
      "searchChallenges routes Master vs ProjectEuler endpoints, encodes multi-value filter query params, and decodes total + models" in {
        for {
          capturedQueriesRef <- Ref.of[IO, List[(String, Map[String, collection.Seq[String]])]](Nil)
          routes = HttpRoutes.of[IO] {
            case req @ GET -> Root / "rest" / "contests" / "master" / "tracks" / "algorithms" / "challenges" =>
              val body = Json.obj(
                "total"  -> 42.asJson,
                "models" -> List(detailJson(id = 1, slug = "solve-me-first", name = "Solve Me First")).asJson
              )
              capturedQueriesRef.update(_ :+ (req.uri.path.renderString, req.multiParams)) *> okJson(body.noSpaces)
            case req @ GET -> Root / "rest" / "contests" / "projecteuler" / "challenges" =>
              val body = Json.obj(
                "total" -> 250.asJson,
                "models" -> List(
                  detailJson(id = 4001, slug = "euler001", name = "Multiples of 3 and 5", contestSlug = "projecteuler")
                ).asJson
              )
              capturedQueriesRef.update(_ :+ (req.uri.path.renderString, req.multiParams)) *> okJson(body.noSpaces)
          }
          manager <- HttpClientManager.inMemory(routes.orNotFound)
          api      = HackerRankApi(manager, fastPoll)
          (masterTotal, masterItems) <- api.searchChallenges(
            offset = 10,
            limit = 20,
            contest = HackerRankContest.Master,
            domainSlug = "algorithms",
            status = List(ChallengeStatus.Solved, ChallengeStatus.Unsolved),
            skills = List(HackerRankChallengeSkill.Basic),
            difficulties = List(ChallengeDifficulty.Easy, ChallengeDifficulty.Medium),
            subdomains = List(HackerRankChallengeSubdomain("Warmup", "warmup"))
          )
          (eulerTotal, eulerItems) <- api.searchChallenges(
            offset = 0,
            limit = 10,
            contest = HackerRankContest.ProjectEuler,
            domainSlug = "projecteuler"
          )
          captured <- capturedQueriesRef.get
        } yield {
          masterTotal shouldBe 42
          masterItems.map(_.slug) shouldBe List("solve-me-first")

          eulerTotal shouldBe 250
          eulerItems.map(_.slug) shouldBe List("euler001")

          val (masterPath, masterParams) = captured(0)
          masterPath shouldBe "/rest/contests/master/tracks/algorithms/challenges"
          masterParams("offset") shouldBe Seq("10")
          masterParams("limit") shouldBe Seq("20")
          masterParams("filters[subdomains][]") shouldBe Seq("warmup")
          masterParams("filters[status][]") shouldBe Seq("solved", "unsolved")
          masterParams("filters[difficulty][]") shouldBe Seq("easy", "medium")
          masterParams("filters[skills][]") shouldBe Seq("Problem Solving (Basic)")

          val (eulerPath, eulerParams) = captured(1)
          eulerPath shouldBe "/rest/contests/projecteuler/challenges"
          eulerParams.keySet shouldBe Set("offset", "limit")
        }
      }

      "searchChallengesWithKeyword queries /appsearch with contest_slug and pairs results with the requested contest" in {
        val routes = HttpRoutes.of[IO] { case req @ GET -> Root / "appsearch" =>
          val contestSlug = req.params.getOrElse("contest_slug", "")
          val query       = req.params.getOrElse("query", "")
          if query == "bad" then okJson("""{"unexpected":[]}""")
          else
            okJson(
              s"""{
                 |  "challenges": [
                 |    {
                 |      "contest_name": "ProjectEuler+",
                 |      "contest_slug": "$contestSlug",
                 |      "challenge_id": 4001,
                 |      "challenge_name": "Project Euler #1: $query",
                 |      "challenge_slug": "euler001",
                 |      "name": "Project Euler #1"
                 |    }
                 |  ]
                 |}""".stripMargin
            )
        }

        for {
          manager <- HttpClientManager.inMemory(routes.orNotFound)
          api      = HackerRankApi(manager, fastPoll)
          results <- api.searchChallengesWithKeyword(HackerRankContest.ProjectEuler, "multiples")
          invalid <- api.searchChallengesWithKeyword(HackerRankContest.Master, "bad").attempt
        } yield {
          results shouldBe List(
            (
              HackerRankContest.ProjectEuler,
              HackerRankChallengeSearchByKeyWord(
                contestName = "ProjectEuler+",
                contestSlug = "projecteuler",
                challengeId = 4001,
                challengeName = "Project Euler #1: multiples",
                challengeSlug = "euler001",
                name = "Project Euler #1"
              )
            )
          )
          invalid.left.toOption.value shouldBe ApiError.InvalidContent(
            CodeDojo.HackerRank,
            "invalid challenges list json"
          )
        }
      }
    }

    "code execution and submission polling streams" - {
      "runAnswer fetches CSRF token, submits compile_tests payload, and polls until status == 1" in {
        val sampleJavaCode = loadResource("apiTestData/hackerrank/RunCode/Code.java")

        for {
          runReqRef    <- Ref.of[IO, Option[(Json, String, String)]](None)
          pollCountRef <- Ref.of[IO, Int](0)
          routes = HttpRoutes.of[IO] {
            case GET -> Root / "challenges" / "a-very-big-sum" / "problem" =>
              Ok("""<html><head><meta id="csrf-token" content="hr-csrf-run" /></head><body>ok</body></html>""")
            case req @ POST -> Root / "rest" / "contests" / "master" / "challenges" / "a-very-big-sum" / "compile_tests" =>
              val csrf   = req.headers.get(CIString("x-csrf-token")).map(_.head.value).getOrElse("")
              val cookie = req.cookies.find(_.name == "remember_hacker_token").map(_.content).getOrElse("")
              req.as[Json].flatMap { body =>
                runReqRef.set(Some((body, csrf, cookie))) *>
                  okJson("""{"model":{"id":778899}}""")
              }
            case GET -> Root / "rest" / "contests" / "master" / "challenges" / "a-very-big-sum" / "compile_tests" / "778899" =>
              pollCountRef.modify(n => (n + 1, n + 1)).flatMap {
                case 1 =>
                  okJson("""{"model":{"id":778899,"status":0,"challenge_id":556}}""")
                case _ =>
                  okJson(
                    """{
                      |  "model": {
                      |    "id": 778899,
                      |    "status": 1,
                      |    "challenge_id": 556,
                      |    "stdin": ["5\n1000000001 1000000002 1000000003 1000000004 1000000005"],
                      |    "stdout": ["5000000015\n"],
                      |    "expected_output": ["5000000015\n"],
                      |    "testcase_status": [1],
                      |    "testcase_message": ["Success"],
                      |    "time": [0.12],
                      |    "memory": [4096],
                      |    "result": 1
                      |  }
                      |}""".stripMargin
                  )
              }
          }
          store <- CookieStore.inMemory(
            Map(CodeDojo.HackerRank.domain -> List(new HttpCookie("remember_hacker_token", "hr-session-1")))
          )
          api = HackerRankApi(Client.fromHttpApp(routes.orNotFound), store, fastPoll)
          events <- api
            .runAnswer("a-very-big-sum", HackerRankContest.Master, Language.Java, LanguageVersion.SpecificVersion("15"), sampleJavaCode)
            .compile
            .toList
          captured <- runReqRef.get
        } yield {
          val (body, csrf, cookie) = captured.value
          csrf shouldBe "hr-csrf-run"
          cookie shouldBe "hr-session-1"
          body.hcursor.get[String]("language") shouldBe Right("java15")
          body.hcursor.get[Boolean]("customtestcase") shouldBe Right(false)
          body.hcursor.get[String]("code") shouldBe Right(sampleJavaCode)

          events should have size 2
          events(0).status shouldBe 0
          events(1).status shouldBe 1
          events(1).stdout shouldBe List("5000000015\n")
          events(1).testcaseMessage shouldBe List("Success")
          events(1).testcaseStatus shouldBe List(1)
        }
      }

      "submitAnswer follows CSRF redirect with cookies, posts submission, and polls until score_processed == 3" in {
        for {
          submitReqRef <- Ref.of[IO, Option[(Json, String, String)]](None)
          pollCountRef <- Ref.of[IO, Int](0)
          routes = HttpRoutes.of[IO] {
            case GET -> Root / "contests" / "projecteuler" / "challenges" / "euler001" / "problem" =>
              Found(Location(uri"/contests/projecteuler/challenges/euler001/problem/canonical"))
                .map(_.addCookie(ResponseCookie("_hrank_session", "refreshed-hr-sess")))
            case GET -> Root / "contests" / "projecteuler" / "challenges" / "euler001" / "problem" / "canonical" =>
              Ok("""<html><head><meta id="csrf-token" content="hr-csrf-euler" /></head><body>ok</body></html>""")
            case req @ POST -> Root / "rest" / "contests" / "projecteuler" / "challenges" / "euler001" / "submissions" =>
              val csrf   = req.headers.get(CIString("x-csrf-token")).map(_.head.value).getOrElse("")
              val cookie = req.cookies.find(_.name == "_hrank_session").map(_.content).getOrElse("")
              req.as[Json].flatMap { body =>
                submitReqRef.set(Some((body, csrf, cookie))) *>
                  okJson("""{"model":{"id":9000001234}}""")
              }
            case GET -> Root / "rest" / "contests" / "projecteuler" / "challenges" / "euler001" / "submissions" / "9000001234" =>
              pollCountRef.modify(n => (n + 1, n + 1)).flatMap {
                case 1 =>
                  okJson(
                    """{
                      |  "model": {
                      |    "id": 9000001234,
                      |    "challenge_id": 4001,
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
                      |    "id": 9000001234,
                      |    "challenge_id": 4001,
                      |    "status": "Processing",
                      |    "score_processed": 1,
                      |    "solved": 0,
                      |    "partial": 1,
                      |    "compile_status": 0,
                      |    "compile_message": "",
                      |    "testcase_status": [1],
                      |    "testcase_message": ["Success"],
                      |    "codechecker_signal": [0],
                      |    "codechecker_time": [0.05],
                      |    "stderr": null
                      |  }
                      |}""".stripMargin
                  )
                case _ =>
                  okJson(
                    """{
                      |  "model": {
                      |    "id": 9000001234,
                      |    "challenge_id": 4001,
                      |    "status": "Accepted",
                      |    "score_processed": 3,
                      |    "solved": 1,
                      |    "partial": 0,
                      |    "compile_status": 0,
                      |    "compile_message": "",
                      |    "testcase_status": [1, 1],
                      |    "testcase_message": ["Success", "Success"],
                      |    "codechecker_signal": [0, 0],
                      |    "codechecker_time": [0.05, 0.08],
                      |    "stderr": null
                      |  }
                      |}""".stripMargin
                  )
              }
          }
          store <- CookieStore.inMemory
          api    = HackerRankApi(Client.fromHttpApp(routes.orNotFound), store, fastPoll)
          events <- api
            .submitAnswer("euler001", HackerRankContest.ProjectEuler, Language.Python, LanguageVersion.SpecificVersion("3"), "print(23)")
            .compile
            .toList
          captured <- submitReqRef.get
        } yield {
          val (body, csrf, sessCookie) = captured.value
          csrf shouldBe "hr-csrf-euler"
          sessCookie shouldBe "refreshed-hr-sess"
          body.hcursor.get[String]("language") shouldBe Right("python3")
          body.hcursor.get[String]("contest_slug") shouldBe Right("projecteuler")
          body.hcursor.get[String]("challenge_slug") shouldBe Right("euler001")
          body.hcursor.get[String]("code") shouldBe Right("print(23)")

          events should have size 3
          events.map(_.scoreProcessed) shouldBe List(0, 1, 3)
          events.last.status shouldBe "Accepted"
          events.last.solved shouldBe 1
          events.last.testcaseStatus shouldBe List(1, 1)
          events.last.codecheckerTime shouldBe List(BigDecimal("0.05"), BigDecimal("0.08"))
        }
      }

      "runAnswer and submitAnswer fail with ApiError.InvalidContent when csrf-token meta tag is missing" in {
        val routes = HttpRoutes.of[IO] {
          case GET -> Root / "challenges" / "missing-csrf" / "problem" =>
            Ok("""<html><head></head><body>No CSRF meta tag</body></html>""")
        }

        for {
          manager   <- HttpClientManager.inMemory(routes.orNotFound)
          api        = HackerRankApi(manager, fastPoll)
          runErr    <- api.runAnswer("missing-csrf", HackerRankContest.Master, Language.Python, LanguageVersion.SpecificVersion("3"), "pass").compile.toList.attempt
          submitErr <- api.submitAnswer("missing-csrf", HackerRankContest.Master, Language.Python, LanguageVersion.SpecificVersion("3"), "pass").compile.toList.attempt
        } yield {
          runErr.left.toOption.value shouldBe ApiError.InvalidContent(CodeDojo.HackerRank, "cannot find csrf token")
          submitErr.left.toOption.value shouldBe ApiError.InvalidContent(CodeDojo.HackerRank, "cannot find csrf token")
        }
      }
    }
  }
}
