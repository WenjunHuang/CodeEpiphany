package com.wenjunhuang.codeepiphany.luogu.services

import cats.effect.{ IO, Ref }
import cats.effect.testing.scalatest.AsyncIOSpec
import com.wenjunhuang.codeepiphany.luogu.models.{
  LuoGuChallengeItem,
  LuoGuDifficulty,
  LuoGuQuestionBank,
  LuoGuSearchOrderBy,
  LuoGuSubmissionResponse,
  LuoGuTag,
  LuoGuUserInfo
}
import com.wenjunhuang.codeepiphany.model.{ CodeDojo, Language, LanguageVersion, OrderDirection, SubmissionResult }
import com.wenjunhuang.codeepiphany.services.http.{ CookieStore, HttpClientManager }
import io.circe.Json
import io.circe.parser.parse
import java.net.URLDecoder
import org.http4s.{ HttpRoutes, MediaType }
import org.http4s.client.Client
import org.http4s.dsl.io.*
import org.http4s.headers.{ `Content-Type`, Referer }
import org.http4s.implicits.*
import org.scalatest.OptionValues
import org.scalatest.freespec.AsyncFreeSpec
import org.scalatest.matchers.should.Matchers
import org.typelevel.ci.CIString
import scodec.bits.ByteVector

import scala.concurrent.duration.*
import scala.io.Source
import scala.util.Using

class LuoGuApiSpec extends AsyncFreeSpec with AsyncIOSpec with Matchers with OptionValues {

  private val fastPoll: FiniteDuration = 1.millis

  private def loadResource(path: String): String =
    Using.resource(Source.fromResource(path, getClass.getClassLoader)(using scala.io.Codec.UTF8))(_.mkString)

  private def lentillePage(json: String, title: String = "洛谷"): String =
    s"""<!DOCTYPE html>
       |<html>
       |<head><title>$title</title></head>
       |<body>
       |<script id="lentille-context" type="application/json">$json</script>
       |</body>
       |</html>""".stripMargin

  private def csrfHomePage(token: String): String =
    s"""<!DOCTYPE html>
       |<html>
       |<head><meta name="csrf-token" content="$token"></head>
       |<body>OK</body>
       |</html>""".stripMargin

  private def antiCrawlerPage(c3vk: String): String =
    s"""<!DOCTYPE html>
       |<html>
       |<head><script>document.cookie="C3VK=$c3vk; max-age=300; path=/";location.reload();</script></head>
       |<body>Checking...</body>
       |</html>""".stripMargin

  private def decodeLegacyRecordJsonFromACResponse(): Json = {
    val html  = loadResource("apiTestData/luogu/ACResponse.html")
    val regex = """(?s:.*decodeURIComponent\("(.*)"\).*)""".r
    val encoded = html match {
      case regex(enc) => enc
      case _          => fail("Expected decodeURIComponent payload in ACResponse.html")
    }
    val legacyJson = parse(URLDecoder.decode(encoded, "UTF-8")).fold(err => fail(err.getMessage), identity)
    val recordJson = legacyJson.hcursor.downField("currentData").downField("record").focus.value
    Json.obj(
      "status" -> Json.fromInt(200),
      "data"   -> Json.obj("record" -> recordJson)
    )
  }

  "LuoGuApi" - {

    "C3VK anti-crawler loop and CSRF token extraction" - {
      "stores C3VK cookie in CookieStore, replays homepage with the cookie, and sends CSRF + C3VK on follow-up requests" in {
        val chineseFixture = loadResource("apiTestData/luogu/chinesecontent.json")

        for {
          homeHitsRef       <- Ref.of[IO, Int](0)
          settingHeadersRef <- Ref.of[IO, Option[(String, String, String)]](None)
          routes = HttpRoutes.of[IO] {
            case req @ GET -> Root =>
              val c3vk = req.cookies.find(_.name == "C3VK").map(_.content)
              homeHitsRef.update(_ + 1) *> {
                c3vk match {
                  case Some("token98765") => Ok(csrfHomePage("csrf-luogu-abc"))
                  case _                  => Ok(antiCrawlerPage("token98765"))
                }
              }
            case req @ GET -> Root / "user" / "setting" =>
              val csrf = req.headers.get(CIString("x-csrf-token")).map(_.head.value).getOrElse("")
              val xhr  = req.headers.get(CIString("x-requested-with")).map(_.head.value).getOrElse("")
              val c3vk = req.cookies.find(_.name == "C3VK").map(_.content).getOrElse("")
              settingHeadersRef.set(Some((csrf, xhr, c3vk))) *>
                Ok(lentillePage(chineseFixture, "用户设置 - 洛谷"))
          }
          store <- CookieStore.inMemory
          api    = LuoGuApi(Client.fromHttpApp(routes.orNotFound), store, fastPoll)
          userInfo <- api.getUserInfo
          homeHits <- homeHitsRef.get
          headers  <- settingHeadersRef.get
          stored   <- store.findCookieForHost(CodeDojo.LuoGu.domain, CIString("C3VK"))
        } yield {
          homeHits shouldBe 2
          headers.value shouldBe ("csrf-luogu-abc", "XMLHttpRequest", "token98765")
          stored.value.getValue shouldBe "token98765"
          userInfo shouldBe LuoGuUserInfo(
            "933293",
            "jatom1111",
            "https://cdn.luogu.com.cn/upload/usericon/933293.png"
          )
        }
      }

      "fails cleanly when anti-crawler C3VK challenge loops indefinitely" in {
        for {
          hitsRef <- Ref.of[IO, Int](0)
          routes = HttpRoutes.of[IO] { case GET -> Root =>
            hitsRef.update(_ + 1) *> Ok(antiCrawlerPage("forever"))
          }
          manager <- HttpClientManager.inMemory(routes.orNotFound)
          result  <- LuoGuApi(manager, fastPoll).getUserInfo.attempt
          hits    <- hitsRef.get
        } yield {
          result.isLeft shouldBe true
          hits shouldBe 6
        }
      }
    }

    "authentication checks" - {
      "checkLogin recognizes logged-in titles, 401 page content, and HTTP errors" in {
        for {
          modeRef <- Ref.of[IO, String]("zh-title")
          routes = HttpRoutes.of[IO] {
            case GET -> Root => Ok(csrfHomePage("csrf-1"))
            case GET -> Root / "user" / "setting" =>
              modeRef.get.flatMap {
                case "zh-title"  => Ok("<html><head><title>用户设置 - 洛谷</title></head><body></body></html>")
                case "en-title"  => Ok("<html><head><title>Welcome - Luogu Spilopelia</title></head><body></body></html>")
                case "401-body"  => Ok("<html><head><title>Error</title></head><body><div id='app'><h1>401 Unauthorized</h1></div></body></html>")
                case "http-401"  => Forbidden("denied")
                case _           => Ok("<html><head><title>Other</title></head><body><div id='app'><h1>OK</h1></div></body></html>")
              }
          }
          manager  <- HttpClientManager.inMemory(routes.orNotFound)
          api       = LuoGuApi(manager, fastPoll)
          zh       <- api.checkLogin()
          _        <- modeRef.set("en-title")
          en       <- api.checkLogin()
          _        <- modeRef.set("401-body")
          body401  <- api.checkLogin()
          _        <- modeRef.set("http-401")
          http401  <- api.checkLogin()
        } yield {
          zh shouldBe true
          en shouldBe true
          body401 shouldBe false
          http401 shouldBe false
        }
      }
    }

    "challenge search" - {
      "sends filter, tag, keyword, and sort query params and decodes lentille-context results" in {
        val searchJson =
          """{
            |  "data": {
            |    "problems": {
            |      "count": 42,
            |      "result": [
            |        {
            |          "pid": "P1001",
            |          "name": "A+B Problem",
            |          "difficulty": 1,
            |          "type": "P",
            |          "totalSubmit": 100000,
            |          "totalAccepted": 60000,
            |          "flag": 5,
            |          "accepted": true,
            |          "submitted": true
            |        }
            |      ]
            |    }
            |  }
            |}""".stripMargin

        for {
          seenParamsRef <- Ref.of[IO, Map[String, String]](Map.empty)
          routes = HttpRoutes.of[IO] {
            case GET -> Root => Ok(csrfHomePage("csrf-search"))
            case req @ GET -> Root / "problem" / "list" =>
              seenParamsRef.set(req.uri.query.params) *> Ok(lentillePage(searchJson))
          }
          manager <- HttpClientManager.inMemory(routes.orNotFound)
          api      = LuoGuApi(manager, fastPoll)
          (count, items) <- api.searchChallenges(
            difficulties = Some(LuoGuDifficulty.Beginner),
            luoguType = Some(LuoGuQuestionBank.P),
            tags = List(LuoGuTag(4, "DP", "algorithm"), LuoGuTag(20, "Graph", "algorithm")),
            keyword = Some("A+B"),
            orderBy = Some((LuoGuSearchOrderBy.Difficulty, OrderDirection.Descending)),
            page = 2
          )
          params <- seenParamsRef.get
        } yield {
          params shouldBe Map(
            "page"         -> "2",
            "_contentOnly" -> "1",
            "difficulty"   -> "1",
            "type"         -> "P",
            "tag"          -> "4,20",
            "keyword"      -> "A+B",
            "orderBy"      -> "difficulty",
            "order"        -> "desc"
          )
          count shouldBe 42
          items shouldBe List(
            LuoGuChallengeItem(
              pid = "P1001",
              name = "A+B Problem",
              difficulty = LuoGuDifficulty.Beginner,
              `type` = LuoGuQuestionBank.P,
              totalSubmit = 100000,
              totalAccepted = 60000,
              flag = 5,
              accepted = true,
              submitted = true
            )
          )
        }
      }
    }

    "challenge parsing and Markdown / LaTeX / table rendering" - {
      "parses recorded chinesecontent.json and japanesecontent.json fixtures accurately" in {
        val chineseJson  = loadResource("apiTestData/luogu/chinesecontent.json")
        val japaneseJson = loadResource("apiTestData/luogu/japanesecontent.json")

        val routes = HttpRoutes.of[IO] {
          case GET -> Root                              => Ok(csrfHomePage("csrf-prob"))
          case GET -> Root / "problem" / "P1526"        => Ok(lentillePage(chineseJson))
          case GET -> Root / "problem" / "AT_awtf2024_b" => Ok(lentillePage(japaneseJson))
        }

        for {
          manager  <- HttpClientManager.inMemory(routes.orNotFound)
          api       = LuoGuApi(manager, fastPoll)
          chinese  <- api.getChallengeData("P1526")
          japanese <- api.getChallengeData("AT_awtf2024_b")
        } yield {
          chinese.pid shouldBe "P1526"
          chinese.name shouldBe "[NOI2003] 智破连环阵"
          chinese.testCases.map(tc => (tc.input, tc.expectedOutput)) shouldBe List(
            ("4 3 6\n0 6\n6 6\n6 0\n0 0\n1 5\n0 3\n1 1\n", "2\n")
          )
          chinese.supportedLanguages should contain allOf (
            (Language.Cpp, LanguageVersion.SpecificVersion("14(GCC 9)")),
            (Language.Cpp, LanguageVersion.SpecificVersion("17")),
            (Language.Cpp, LanguageVersion.SpecificVersion("20")),
            (Language.Java, LanguageVersion.SpecificVersion("8")),
            (Language.Java, LanguageVersion.SpecificVersion("21")),
            (Language.Python, LanguageVersion.SpecificVersion("3")),
            (Language.GO, LanguageVersion.AnyVersion),
            (Language.Rust, LanguageVersion.AnyVersion)
          )
          chinese.description should include("<h1>P1526 [NOI2003] 智破连环阵</h1>")
          chinese.description should include("2.0s")
          chinese.description should include("125.0MB")
          chinese.description should include("<h2>题目描述</h2>")
          chinese.description should include("<h2>输入格式</h2>")
          chinese.description should include("<h2>输出格式</h2>")
          chinese.description should include("<h2>样例1</h2>")
          chinese.description should include("<h2>说明/提示</h2>")
          chinese.description should not include "<h2>题意翻译</h2>"

          japanese.pid shouldBe "AT_awtf2024_b"
          japanese.name shouldBe "01 Inversion Expected"
          japanese.testCases should have size 5
          (japanese.testCases.head.input, japanese.testCases.head.expectedOutput) shouldBe ("2\r\n10", "1")
          (japanese.testCases(1).input, japanese.testCases(1).expectedOutput) shouldBe ("3\r\n110", "499122178")
          japanese.description should include("<h1>AT_awtf2024_b 01 Inversion Expected</h1>")
          japanese.description should include("2.0s")
          japanese.description should include("2048.0MB")
          japanese.description should include("<h2>题意翻译</h2>")
          japanese.description should include("998244353")
        }
      }

      "supports current data.problem.name schema, protects display LaTeX backslashes, and renders Markdown tables" in {
        val modernProblemJson =
          """{
            |  "data": {
            |    "problem": {
            |      "pid": "P9999",
            |      "name": "Matrix & Table Demo",
            |      "acceptLanguages": [12, 7],
            |      "samples": [["1 2\n", "3\n"]],
            |      "limits": { "time": [1500], "memory": [524288] },
            |      "translation": "",
            |      "content": {
            |        "description": "Compute:\n\n$$\n\\begin{pmatrix} a & b \\\\ c & d \\end{pmatrix} = \\frac{1}{2}\n$$\n\n| Subtask | Score | Limit |\n| --- | --- | --- |\n| 1 | 40 | $n \\le 10$ |\n| 2 | 60 | $n \\le 10^5$ |",
            |        "formatI": "Two integers $a, b$.",
            |        "formatO": "One integer.",
            |        "hint": "Use $$O(n \\log n)$$."
            |      }
            |    }
            |  }
            |}""".stripMargin

        val routes = HttpRoutes.of[IO] {
          case GET -> Root                      => Ok(csrfHomePage("csrf-modern"))
          case GET -> Root / "problem" / "P9999" => Ok(lentillePage(modernProblemJson))
        }

        for {
          manager <- HttpClientManager.inMemory(routes.orNotFound)
          data    <- LuoGuApi(manager, fastPoll).getChallengeData("P9999")
        } yield {
          data.pid shouldBe "P9999"
          data.name shouldBe "Matrix & Table Demo"
          data.supportedLanguages shouldBe Set(
            (Language.Cpp, LanguageVersion.SpecificVersion("17")),
            (Language.Python, LanguageVersion.SpecificVersion("3"))
          )
          data.description should include("<h1>P9999 Matrix &amp; Table Demo</h1>")
          data.description should include("1.5s")
          data.description should include("512.0MB")
          // Display LaTeX delimiters and single/double backslashes must survive Flexmark rendering intact.
          data.description should include("""$$\n\begin{pmatrix} a & b \\ c & d \end{pmatrix} = \frac{1}{2}\n$$""".replace("\\n", "\n"))
          data.description should include("""$$O(n \log n)$$""")
          data.description should not include "<pre class='latex'>"
          // Markdown table must be rendered via Flexmark TablesExtension.
          data.description should include("<table>")
          data.description should include("<th>Subtask</th>")
          data.description should include("<td>40</td>")
          data.description should include("<td>60</td>")
        }
      }
    }

    "submission, captcha handling, and data.record.detail verdict polling" - {
      "submits code, polls through Processing and 503 retries, and parses AC record derived from recorded ACResponse.html" in {
        val acRecordJson = decodeLegacyRecordJsonFromACResponse().noSpaces

        def processingRecordJson(status: Int): String =
          s"""{"status":200,"data":{"record":{"id":203319861,"status":$status,"detail":{"compileResult":{"success":true,"message":null},"judgeResult":{"subtasks":[]}}}}}"""

        for {
          submitMetaRef <- Ref.of[IO, Option[(String, String, String, String)]](None)
          pollCountRef  <- Ref.of[IO, Int](0)
          routes = HttpRoutes.of[IO] {
            case GET -> Root => Ok(csrfHomePage("csrf-submit"))
            case req @ POST -> Root / "fe" / "api" / "problem" / "submit" / "P1000" =>
              req.as[String].flatMap { body =>
                val csrf    = req.headers.get(CIString("x-csrf-token")).map(_.head.value).getOrElse("")
                val xhr     = req.headers.get(CIString("x-requested-with")).map(_.head.value).getOrElse("")
                val referer = req.headers.get[Referer].map(_.uri.renderString).getOrElse("")
                submitMetaRef.set(Some((csrf, xhr, referer, body))) *>
                  Ok("""{"rid": 203319861}""", `Content-Type`(MediaType.application.json))
              }
            case GET -> Root / "record" / "203319861" =>
              pollCountRef.modify(n => (n + 1, n + 1)).flatMap {
                case 1 => Ok(lentillePage(processingRecordJson(0)))
                case 2 => Ok(lentillePage(processingRecordJson(1)))
                case 3 => ServiceUnavailable("rate limited")
                case _ => Ok(lentillePage(acRecordJson))
              }
          }
          manager <- HttpClientManager.inMemory(routes.orNotFound)
          api      = LuoGuApi(manager, fastPoll)
          emitted <- api
            .submitAnswer("P1000", "4", "int main() { return 0; }", _ => IO.raiseError(new AssertionError("unexpected captcha")))
            .compile
            .toList
          submitMeta <- submitMetaRef.get
          pollCount  <- pollCountRef.get
        } yield {
          val (csrf, xhr, referer, rawBody) = submitMeta.value
          csrf shouldBe "csrf-submit"
          xhr shouldBe "XMLHttpRequest"
          referer shouldBe "https://www.luogu.com.cn/problem/P1000"
          val parsedBody = parse(rawBody).fold(e => fail(e.getMessage), identity)
          parsedBody.hcursor.get[Int]("lang") shouldBe Right(4)
          parsedBody.hcursor.get[Int]("enableO2") shouldBe Right(1)
          parsedBody.hcursor.get[String]("code") shouldBe Right("int main() { return 0; }")

          pollCount shouldBe 4
          emitted shouldBe List(
            LuoGuSubmissionResponse("203319861", SubmissionResult.Processing, ""),
            LuoGuSubmissionResponse("203319861", SubmissionResult.Processing, ""),
            LuoGuSubmissionResponse("203319861", SubmissionResult.Processing, ""),
            LuoGuSubmissionResponse("203319861", SubmissionResult.Success, "")
          )
        }
      }

      "extracts subtask verdicts (TLE, MLE, RE, OLE, WA) from current data.record.detail path for both array and object subtasks" in {
        val recordPayloads: Map[String, (String, SubmissionResult)] = Map(
          "101" -> (
            """{"data":{"record":{"status":14,"detail":{"judgeResult":{"subtasks":[{"id":0,"status":14,"testCases":[{"id":0,"status":12},{"id":1,"status":5}]}]}}}}}""",
            SubmissionResult.Timeout
          ),
          "102" -> (
            """{"data":{"record":{"status":14,"detail":{"judgeResult":{"subtasks":{"0":{"id":0,"status":14,"testCases":{"0":{"id":0,"status":12},"1":{"id":1,"status":4}}}}}}}}}""",
            SubmissionResult.MemoryLimitExceeded
          ),
          "103" -> (
            """{"data":{"record":{"status":14,"detail":{"judgeResult":{"subtasks":[{"id":0,"status":14,"testCases":[{"id":0,"status":7}]}]}}}}}""",
            SubmissionResult.RuntimeError
          ),
          "104" -> (
            """{"data":{"record":{"status":14,"detail":{"judgeResult":{"subtasks":[{"id":0,"status":14,"testCases":[{"id":0,"status":3}]}]}}}}}""",
            SubmissionResult.OutputLimitExceeded
          ),
          "105" -> (
            """{"data":{"record":{"status":14,"detail":{"judgeResult":{"subtasks":[{"id":0,"status":14,"testCases":[{"id":0,"status":6}]}]}}}}}""",
            SubmissionResult.Failure
          )
        )

        val routes = HttpRoutes.of[IO] {
          case GET -> Root => Ok(csrfHomePage("csrf-verdicts"))
          case req @ POST -> Root / "fe" / "api" / "problem" / "submit" / "P1000" =>
            req.as[String].flatMap { body =>
              val rid = parse(body).toOption.flatMap(_.hcursor.get[String]("code").toOption).value
              Ok(s"""{"rid": $rid}""", `Content-Type`(MediaType.application.json))
            }
          case GET -> Root / "record" / rid =>
            Ok(lentillePage(recordPayloads(rid)._1))
        }

        for {
          manager <- HttpClientManager.inMemory(routes.orNotFound)
          api      = LuoGuApi(manager, fastPoll)
          actual <- recordPayloads.keys.toList.sorted.foldLeft(IO.pure(Map.empty[String, LuoGuSubmissionResponse])) {
            case (accIO, rid) =>
              for {
                acc <- accIO
                emitted <- api
                  .submitAnswer("P1000", "12", rid, _ => IO.raiseError(new AssertionError("unexpected captcha")))
                  .compile
                  .toList
              } yield acc + (rid -> emitted.last)
          }
        } yield {
          recordPayloads.foreach { case (rid, (_, expectedVerdict)) =>
            withClue(s"record $rid: ") {
              actual(rid) shouldBe LuoGuSubmissionResponse(rid, expectedVerdict, "")
            }
          }
          succeed
        }
      }

      "extracts compiler error message from current data.record.detail.compileResult.message path" in {
        val compileErrorPayload =
          """{
            |  "data": {
            |    "record": {
            |      "id": 203319999,
            |      "status": 2,
            |      "detail": {
            |        "compileResult": {
            |          "success": false,
            |          "message": "main.cpp:4:12: error: expected ';' before 'return'"
            |        },
            |        "judgeResult": null
            |      }
            |    }
            |  }
            |}""".stripMargin

        val routes = HttpRoutes.of[IO] {
          case GET -> Root => Ok(csrfHomePage("csrf-ce"))
          case POST -> Root / "fe" / "api" / "problem" / "submit" / "P1000" =>
            Ok("""{"rid": 203319999}""", `Content-Type`(MediaType.application.json))
          case GET -> Root / "record" / "203319999" =>
            Ok(lentillePage(compileErrorPayload))
        }

        for {
          manager <- HttpClientManager.inMemory(routes.orNotFound)
          emitted <- LuoGuApi(manager, fastPoll)
            .submitAnswer("P1000", "12", "int main() { return 0 }", _ => IO.raiseError(new AssertionError("unexpected captcha")))
            .compile
            .toList
        } yield {
          emitted shouldBe List(
            LuoGuSubmissionResponse("203319999", SubmissionResult.Processing, ""),
            LuoGuSubmissionResponse(
              "203319999",
              SubmissionResult.CompilationError,
              "main.cpp:4:12: error: expected ';' before 'return'"
            )
          )
        }
      }

      "handles both YiDun interactive captcha and image captcha challenges before retrying submission" in {
        val pngBytes = ByteVector(0x89, 0x50, 0x4e, 0x47)
        val acJson   = """{"data":{"record":{"status":12,"detail":{"compileResult":{"success":true,"message":null},"judgeResult":{"subtasks":[]}}}}}"""

        for {
          seenCaptchasRef <- Ref.of[IO, List[AnswerCaptcha]](Nil)
          routes = HttpRoutes.of[IO] {
            case GET -> Root => Ok(csrfHomePage("csrf-cap"))
            case req @ POST -> Root / "fe" / "api" / "problem" / "submit" / "P1000" =>
              req.as[String].flatMap { body =>
                val json    = parse(body).fold(e => fail(e.getMessage), identity)
                val code    = json.hcursor.get[String]("code").getOrElse("")
                val captcha = json.hcursor.get[String]("captcha").toOption
                (code, captcha) match {
                  case ("yidun-case", None) =>
                    Forbidden(
                      """{"errorType":"Luogu\\Exception\\InvalidCaptchaException","errorData":{"interactive":{"state":"state-xyz"}}}""",
                      `Content-Type`(MediaType.application.json)
                    )
                  case ("yidun-case", Some("yidun-token")) =>
                    Ok("""{"rid": 301}""", `Content-Type`(MediaType.application.json))
                  case ("image-case", None) =>
                    Forbidden(
                      """{"errorType":"Luogu\\Exception\\InvalidCaptchaException"}""",
                      `Content-Type`(MediaType.application.json)
                    )
                  case ("image-case", Some("img-42")) =>
                    Ok("""{"rid": 302}""", `Content-Type`(MediaType.application.json))
                  case _ =>
                    BadRequest("unexpected captcha state")
                }
              }
            case GET -> Root / "api" / "verify" / "captcha" =>
              Ok(pngBytes.toArray, `Content-Type`(MediaType.image.png))
            case GET -> Root / "record" / _ =>
              Ok(lentillePage(acJson))
          }
          manager <- HttpClientManager.inMemory(routes.orNotFound)
          api      = LuoGuApi(manager, fastPoll)
          handler: (AnswerCaptcha => IO[String]) = {
            case c @ AnswerCaptcha.YiDun(_, _) =>
              seenCaptchasRef.update(_ :+ c).as("yidun-token")
            case c @ AnswerCaptcha.Image(_) =>
              seenCaptchasRef.update(_ :+ c).as("img-42")
          }
          yidunRes     <- api.submitAnswer("P1000", "12", "yidun-case", handler).compile.toList
          imageRes     <- api.submitAnswer("P1000", "12", "image-case", handler).compile.toList
          seenCaptchas <- seenCaptchasRef.get
        } yield {
          yidunRes.last shouldBe LuoGuSubmissionResponse("301", SubmissionResult.Success, "")
          imageRes.last shouldBe LuoGuSubmissionResponse("302", SubmissionResult.Success, "")
          seenCaptchas shouldBe List(
            AnswerCaptcha.YiDun("yidun-case", "state-xyz"),
            AnswerCaptcha.Image(pngBytes)
          )
        }
      }
    }
  }
}
