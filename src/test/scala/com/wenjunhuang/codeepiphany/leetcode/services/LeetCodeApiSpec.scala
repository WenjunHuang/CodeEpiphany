package com.wenjunhuang.codeepiphany.leetcode.services

import cats.effect.{ IO, Ref }
import cats.effect.testing.scalatest.AsyncIOSpec
import com.wenjunhuang.codeepiphany.leetcode.models.*
import com.wenjunhuang.codeepiphany.leetcode.models.runCode.LeetCodeRunResult
import com.wenjunhuang.codeepiphany.leetcode.models.submitAnswer.LeetCodeSubmitAnswerResult
import com.wenjunhuang.codeepiphany.model.*
import com.wenjunhuang.codeepiphany.services.http.{ CookieStore, HttpClientManager }
import io.circe.Json
import java.net.HttpCookie
import org.http4s.{ HttpRoutes, MediaType, ResponseCookie }
import org.http4s.circe.jsonDecoder
import org.http4s.client.Client
import org.http4s.dsl.io.*
import org.http4s.headers.{ `Content-Type`, Referer }
import org.http4s.implicits.*
import org.scalatest.OptionValues
import org.scalatest.freespec.AsyncFreeSpec
import org.scalatest.matchers.should.Matchers
import org.typelevel.ci.CIString

import scala.concurrent.duration.*

class LeetCodeApiSpec extends AsyncFreeSpec with AsyncIOSpec with Matchers with OptionValues {

  private val fastPoll: FiniteDuration = 1.millis

  private def okJson(body: String) =
    Ok(body, `Content-Type`(MediaType.application.json))

  "LeetCodeApi" - {

    "CSRF token, cookie handling, authentication, and user info" - {
      "getCSRFToken captures csrftoken from /api/home/ Set-Cookie, falls back to CookieStore, and returns empty when absent" in {
        for {
          modeRef <- Ref.of[IO, String]("issue")
          routes = HttpRoutes.of[IO] { case GET -> Root / "api" / "home" / "" =>
            modeRef.get.flatMap {
              case "issue" =>
                Ok("ok").map(_.addCookie(ResponseCookie("csrftoken", "csrf-fresh-123")))
              case _ =>
                Ok("ok")
            }
          }
          store       <- CookieStore.inMemory
          api          = LeetCodeApi(CodeDojo.LeetCode, Client.fromHttpApp(routes.orNotFound), store, fastPoll)
          fresh       <- api.getCSRFToken
          stored      <- store.findCookieForHost(CodeDojo.LeetCode.domain, CIString("csrftoken"))
          _           <- modeRef.set("omit")
          fromStore   <- api.getCSRFToken
          _           <- store.clearCookiesForHost(CodeDojo.LeetCode.domain)
          whenMissing <- api.getCSRFToken
        } yield {
          fresh shouldBe "csrf-fresh-123"
          stored.value.getValue shouldBe "csrf-fresh-123"
          fromStore shouldBe "csrf-fresh-123"
          whenMissing shouldBe ""
        }
      }

      "checkLogin sends globalData GraphQL with CSRF, Referer, and session cookie, handling signed-in, signed-out, and HTTP error responses" in {
        for {
          capturedRef <- Ref.of[IO, Option[(String, String, String, String)]](None)
          routes = HttpRoutes.of[IO] {
            case GET -> Root / "api" / "home" / "" =>
              Ok("ok").map(_.addCookie(ResponseCookie("csrftoken", "csrf-lc-auth")))
            case req @ POST -> Root / "graphql" / "" =>
              req.as[Json].flatMap { body =>
                val opName  = body.hcursor.get[String]("operationName").getOrElse("")
                val csrf    = req.headers.get(CIString("x-csrftoken")).map(_.head.value).getOrElse("")
                val referer = req.headers.get[Referer].map(_.uri.renderString).getOrElse("")
                val session = req.cookies.find(_.name == "LEETCODE_SESSION").map(_.content).getOrElse("")
                capturedRef.set(Some((opName, csrf, referer, session))) *> {
                  session match {
                    case "valid-jwt" =>
                      okJson("""{"data":{"userStatus":{"isSignedIn":true}}}""")
                    case "blocked" =>
                      Forbidden("blocked")
                    case "malformed" =>
                      okJson("""{"data":{}}""")
                    case _ =>
                      okJson("""{"data":{"userStatus":{"isSignedIn":false}}}""")
                  }
                }
              }
          }
          store <- CookieStore.inMemory(
            Map(CodeDojo.LeetCode.domain -> List(new HttpCookie("LEETCODE_SESSION", "valid-jwt")))
          )
          api         = LeetCodeApi(CodeDojo.LeetCode, Client.fromHttpApp(routes.orNotFound), store, fastPoll)
          signedIn   <- api.checkLogin()
          captured   <- capturedRef.get
          _          <- store.clearCookiesForHost(CodeDojo.LeetCode.domain)
          signedOut  <- api.checkLogin()
          _          <- store.updateCookiesForHost(CodeDojo.LeetCode.domain, List(new HttpCookie("LEETCODE_SESSION", "blocked")))
          httpFailed <- api.checkLogin()
          _          <- store.updateCookiesForHost(CodeDojo.LeetCode.domain, List(new HttpCookie("LEETCODE_SESSION", "malformed")))
          malformed  <- api.checkLogin().attempt
        } yield {
          signedIn shouldBe true
          captured.value shouldBe ("globalData", "csrf-lc-auth", "https://leetcode.com/", "valid-jwt")
          signedOut shouldBe false
          httpFailed shouldBe false
          malformed.left.toOption.value shouldBe ApiError.InvalidContent(
            CodeDojo.LeetCode,
            "can not find 'data.userStatus.isSignedIn' in json"
          )
        }
      }

      "getUserInfo decodes profile fields for LeetCodeCN and raises InvalidContent when userStatus is missing" in {
        for {
          refererRef <- Ref.of[IO, String]("")
          validRef   <- Ref.of[IO, Boolean](true)
          routes = HttpRoutes.of[IO] {
            case GET -> Root / "api" / "home" / "" =>
              Ok("ok").map(_.addCookie(ResponseCookie("csrftoken", "csrf-cn")))
            case req @ POST -> Root / "graphql" / "" =>
              refererRef.set(req.headers.get[Referer].map(_.uri.renderString).getOrElse("")) *>
                validRef.get.flatMap {
                  case true =>
                    okJson(
                      """{
                        |  "data": {
                        |    "userStatus": {
                        |      "isSignedIn": true,
                        |      "isPremium": true,
                        |      "username": "cn_coder",
                        |      "realName": "张伟",
                        |      "avatar": "https://assets.leetcode.cn/avatar.png",
                        |      "userSlug": "cn-coder"
                        |    }
                        |  }
                        |}""".stripMargin
                    )
                  case false =>
                    okJson("""{"data":{}}""")
                }
          }
          manager <- HttpClientManager.inMemory(routes.orNotFound)
          api      = LeetCodeApi(CodeDojo.LeetCodeCN, manager, fastPoll)
          info    <- api.getUserInfo
          referer <- refererRef.get
          _       <- validRef.set(false)
          failed  <- api.getUserInfo.attempt
        } yield {
          referer shouldBe "https://leetcode.cn/"
          info shouldBe LeetCodeUserInfo(
            isSignedIn = true,
            isPremium = Some(true),
            username = Some("cn_coder"),
            realName = Some("张伟"),
            avatar = Some("https://assets.leetcode.cn/avatar.png"),
            userSlug = Some("cn-coder")
          )
          failed.left.toOption.value shouldBe ApiError.InvalidContent(
            CodeDojo.LeetCodeCN,
            "can not find 'data.userStatus' in json"
          )
        }
      }
    }

    "metadata and tag endpoints" - {
      "parses favorites, categories, REST tags on LeetCode, and GraphQL grouped tags on LeetCodeCN" in {
        val routes = HttpRoutes.of[IO] {
          case GET -> Root / "api" / "home" / "" =>
            Ok("ok").map(_.addCookie(ResponseCookie("csrftoken", "csrf-meta")))
          case GET -> Root / "problems" / "api" / "favorites" / "" =>
            okJson("""[{"id":"top-interview-150","name":"Top Interview 150","type":"NORMAL"}]""")
          case GET -> Root / "problems" / "api" / "card-info" / "" =>
            okJson(
              """{
                |  "categories": {
                |    "0": [
                |      {"title":"Algorithms","url":"/problemset/algorithms/","slug":"algorithms"},
                |      {"title":"Database","url":"/problemset/database/","slug":"database"}
                |    ]
                |  }
                |}""".stripMargin
            )
          case GET -> Root / "problems" / "api" / "tags" / "" =>
            okJson(
              """{
                |  "topics": [
                |    {"name":"Array","slug":"array","questions":[1,2,3]},
                |    {"name":"Dynamic Programming","slug":"dynamic-programming","questions":[10,20]}
                |  ]
                |}""".stripMargin
            )
          case req @ POST -> Root / "graphql" / "" =>
            req.as[Json].flatMap { body =>
              body.hcursor.get[String]("operationName").getOrElse("") match {
                case "questionTagTypeWithTags" =>
                  okJson(
                    """{
                      |  "data": {
                      |    "questionTagTypeWithTags": [
                      |      {
                      |        "name": "Fundamental",
                      |        "transName": "基本",
                      |        "tagRelation": [
                      |          {
                      |            "questionNum": 150,
                      |            "tag": {
                      |              "id": "tag-1",
                      |              "name": "Array",
                      |              "nameTranslated": "数组",
                      |              "slug": "array"
                      |            }
                      |          }
                      |        ]
                      |      }
                      |    ]
                      |  }
                      |}""".stripMargin
                  )
                case "problemsetCompanyTags" =>
                  okJson("""{"data":{"problemsetCompanyTags":[{"name":"Google","slug":"google"}]}}""")
                case "problemsetPositionTags" =>
                  okJson(
                    """{"data":{"problemsetPositionTags":[{"name":"Backend","nameTranslated":"后端","slug":"backend"}]}}"""
                  )
                case other =>
                  BadRequest(s"unexpected op $other")
              }
            }
        }

        for {
          manager   <- HttpClientManager.inMemory(routes.orNotFound)
          lcApi      = LeetCodeApi(CodeDojo.LeetCode, manager, fastPoll)
          cnApi      = LeetCodeApi(CodeDojo.LeetCodeCN, manager, fastPoll)
          favorites <- lcApi.getFavoriteList
          cats      <- lcApi.getCategoryList
          lcTags    <- lcApi.getTagTypeWithTags
          cnTags    <- cnApi.getTagTypeWithTags
          companies <- lcApi.getCompanyTags
          positions <- cnApi.getPositionTags
        } yield {
          favorites shouldBe List(LeetCodeFavoriteItem("top-interview-150", "Top Interview 150", "NORMAL"))
          cats shouldBe List(
            LeetCodeCategoryListItem("Algorithms", "/problemset/algorithms/", "algorithms"),
            LeetCodeCategoryListItem("Database", "/problemset/database/", "database")
          )
          lcTags shouldBe List(
            LeetCodeTagTypeWithTags(
              "All Tags",
              None,
              List(
                LeetCodeTagRelation(3, LeetCodeTag(None, "Array", None, "array", List(1, 2, 3))),
                LeetCodeTagRelation(2, LeetCodeTag(None, "Dynamic Programming", None, "dynamic-programming", List(10, 20)))
              )
            )
          )
          cnTags shouldBe List(
            LeetCodeTagTypeWithTags(
              "Fundamental",
              Some("基本"),
              List(
                LeetCodeTagRelation(
                  150,
                  LeetCodeTag(Some("tag-1"), "Array", Some("数组"), "array", Nil)
                )
              )
            )
          )
          companies shouldBe List(LeetCodeProblemsetCompanyTag("Google", "google"))
          positions shouldBe List(LeetCodeProblemsetPositionTag("Backend", Some("后端"), "backend"))
        }
      }

      "getQuestionCompanyTags parses both companyTagsV2.companyTagInfoNodes and legacy companyTags fallback" in {
        for {
          useV2Ref <- Ref.of[IO, Boolean](true)
          routes = HttpRoutes.of[IO] {
            case GET -> Root / "api" / "home" / "" => Ok("ok")
            case POST -> Root / "graphql" / "" =>
              useV2Ref.get.flatMap {
                case true =>
                  okJson(
                    """{
                      |  "data": {
                      |    "companyTagsV2": {
                      |      "companyTagInfoNodes": [
                      |        {"name":"Meta","slug":"facebook","id":"c1","questionCount":420}
                      |      ]
                      |    }
                      |  }
                      |}""".stripMargin
                  )
                case false =>
                  okJson(
                    """{
                      |  "data": {
                      |    "companyTags": [
                      |      {"name":"Amazon","slug":"amazon","id":"c2","questionCount":310}
                      |    ]
                      |  }
                      |}""".stripMargin
                  )
              }
          }
          manager  <- HttpClientManager.inMemory(routes.orNotFound)
          api       = LeetCodeApi(CodeDojo.LeetCode, manager, fastPoll)
          v2Tags   <- api.getQuestionCompanyTags
          _        <- useV2Ref.set(false)
          v1Tags   <- api.getQuestionCompanyTags
        } yield {
          v2Tags shouldBe List(LeetCodeQuestionCompanyTag("Meta", "facebook", "c1", 420))
          v1Tags shouldBe List(LeetCodeQuestionCompanyTag("Amazon", "amazon", "c2", 310))
        }
      }
    }

    "challenge search and question fetching" - {
      "searchChallenges maps LeetCode V2 response to V1, delegates LeetCode favorite search to favoriteQuestionList, and uses V1 filters on LeetCodeCN" in {
        for {
          requestsRef <- Ref.of[IO, List[(String, Json)]](Nil)
          routes = HttpRoutes.of[IO] {
            case GET -> Root / "api" / "home" / "" =>
              Ok("ok").map(_.addCookie(ResponseCookie("csrftoken", "csrf-search")))
            case req @ POST -> Root / "graphql" / "" =>
              req.as[Json].flatMap { body =>
                val opName = body.hcursor.get[String]("operationName").getOrElse("")
                val vars   = body.hcursor.downField("variables").focus.getOrElse(Json.Null)
                requestsRef.update(_ :+ (opName, vars)) *> {
                  opName match {
                    case "problemsetQuestionListV2" =>
                      okJson(
                        """{
                          |  "data": {
                          |    "problemsetQuestionListV2": {
                          |      "totalLength": 2,
                          |      "questions": [
                          |        {
                          |          "acRate": 53.2,
                          |          "difficulty": "EASY",
                          |          "frequency": 88.5,
                          |          "paidOnly": false,
                          |          "status": "SOLVED",
                          |          "questionFrontendId": "1",
                          |          "title": "Two Sum",
                          |          "titleSlug": "two-sum"
                          |        }
                          |      ]
                          |    }
                          |  }
                          |}""".stripMargin
                      )
                    case "favoriteQuestionList" =>
                      okJson(
                        """{
                          |  "data": {
                          |    "favoriteQuestionList": {
                          |      "total": 1,
                          |      "questions": [
                          |        {
                          |          "acRate": 41.0,
                          |          "difficulty": "MEDIUM",
                          |          "freqBar": 70.0,
                          |          "paidOnly": true,
                          |          "status": "ATTEMPTED",
                          |          "questionFrontendId": "146",
                          |          "title": "LRU Cache",
                          |          "translatedTitle": "LRU 缓存",
                          |          "titleSlug": "lru-cache"
                          |        }
                          |      ]
                          |    }
                          |  }
                          |}""".stripMargin
                      )
                    case "problemsetQuestionList" =>
                      okJson(
                        """{
                          |  "data": {
                          |    "problemsetQuestionList": {
                          |      "total": 1,
                          |      "questions": [
                          |        {
                          |          "acRate": 54.1,
                          |          "difficulty": "EASY",
                          |          "freqBar": 95.0,
                          |          "paidOnly": false,
                          |          "solutionNum": 12000,
                          |          "status": "AC",
                          |          "frontendQuestionId": "1",
                          |          "title": "Two Sum",
                          |          "titleCn": "两数之和",
                          |          "titleSlug": "two-sum"
                          |        }
                          |      ]
                          |    }
                          |  }
                          |}""".stripMargin
                      )
                    case other =>
                      BadRequest(s"unexpected op $other")
                  }
                }
              }
          }
          manager <- HttpClientManager.inMemory(routes.orNotFound)
          lcApi    = LeetCodeApi(CodeDojo.LeetCode, manager, fastPoll)
          cnApi    = LeetCodeApi(CodeDojo.LeetCodeCN, manager, fastPoll)
          arrayTag = LeetCodeTag(None, "Array", None, "array")
          algoCat  = LeetCodeCategoryListItem("Algorithms", "/algorithms", "algorithms")
          fav      = LeetCodeFavoriteItem("top-100", "Top 100", "NORMAL")

          lcRes <- lcApi.searchChallenges(
            offset = 10,
            limit = 20,
            category = Some(algoCat),
            favorite = None,
            difficulty = Some(ChallengeDifficulty.Easy),
            status = Some(ChallengeStatus.Solved),
            tags = List(arrayTag),
            orderBy = Some((LeetCodeSearchOrderBy.ACRate, OrderDirection.Descending))
          )
          lcFavRes <- lcApi.searchChallenges(
            offset = 0,
            limit = 10,
            category = None,
            favorite = Some(fav),
            difficulty = Some(ChallengeDifficulty.Medium),
            status = Some(ChallengeStatus.Tried),
            tags = Nil,
            orderBy = None
          )
          cnRes <- cnApi.searchChallenges(
            offset = 0,
            limit = 50,
            category = None,
            favorite = Some(fav),
            difficulty = Some(ChallengeDifficulty.Easy),
            status = Some(ChallengeStatus.Solved),
            tags = List(arrayTag),
            orderBy = Some((LeetCodeSearchOrderBy.Difficulty, OrderDirection.Ascending))
          )
          companyRes <- cnApi.searchCompanyChallenges(
            offset = 5,
            limit = 15,
            interviewPeriodSlug = Some("thirty-days"),
            companySlugs = List("bytedance", "tencent"),
            positionSlugs = List("backend"),
            difficulty = Some(ChallengeDifficulty.Hard),
            status = Some(ChallengeStatus.Unsolved),
            tags = List(arrayTag),
            orderBy = Some((LeetCodeSearchOrderBy.Frequency, OrderDirection.Descending))
          )
          requests <- requestsRef.get
        } yield {
          lcRes shouldBe LeetCodeChallengeList(
            questions = List(
              LeetCodeChallengeListItem(
                acRate = 53.2,
                difficulty = "EASY",
                freqBar = Some(88.5),
                paidOnly = false,
                solutionNum = None,
                status = Some("SOLVED"),
                frontendQuestionId = "1",
                title = "Two Sum",
                titleCn = None,
                titleSlug = "two-sum"
              )
            ),
            total = 2
          )
          lcFavRes.total shouldBe 1
          lcFavRes.questions.map(_.titleSlug) shouldBe List("lru-cache")

          cnRes.total shouldBe 1
          cnRes.questions.head.titleCn shouldBe Some("两数之和")
          cnRes.questions.head.solutionNum shouldBe Some(12000)

          companyRes.total shouldBe 1
          companyRes.questions.head.titleCn shouldBe Some("LRU 缓存")

          requests.map(_._1) shouldBe List(
            "problemsetQuestionListV2",
            "favoriteQuestionList",
            "problemsetQuestionList",
            "favoriteQuestionList"
          )

          val lcVars = requests(0)._2.hcursor
          lcVars.get[Int]("skip") shouldBe Right(10)
          lcVars.get[String]("categorySlug") shouldBe Right("algorithms")
          lcVars.downField("filters").downField("difficultyFilter").get[List[String]]("difficulties") shouldBe Right(List("EASY"))
          lcVars.downField("filters").downField("statusFilter").get[List[String]]("questionStatuses") shouldBe Right(List("SOLVED"))
          lcVars.downField("sortBy").get[String]("sortField") shouldBe Right("AC_RATE")
          lcVars.downField("sortBy").get[String]("sortOrder") shouldBe Right("DESCENDING")

          val lcFavVars = requests(1)._2.hcursor
          lcFavVars.get[String]("favoriteSlug") shouldBe Right("top-100")

          val cnVars = requests(2)._2.hcursor
          cnVars.get[String]("categorySlug") shouldBe Right("all-code-essentials")
          cnVars.downField("filters").get[String]("listId") shouldBe Right("top-100")
          cnVars.downField("filters").get[String]("status") shouldBe Right("AC")
          cnVars.downField("filters").get[String]("orderBy") shouldBe Right("DIFFICULTY")

          val companyVars = requests(3)._2.hcursor
          companyVars.get[String]("favoriteSlug") shouldBe Right("bytedance-thirty-days")
          companyVars.downField("filtersV2").downField("companyFilter").get[List[String]]("companySlugs") shouldBe Right(
            List("tencent")
          )
          companyVars.downField("filtersV2").downField("positionFilter").get[List[String]]("positionSlugs") shouldBe Right(
            List("backend")
          )
        }
      }

      "searchChallengesWithKeyword sends keyword in searchKeyword on LeetCode and filters.searchKeywords on LeetCodeCN" in {
        for {
          capturedRef <- Ref.of[IO, List[(String, Json)]](Nil)
          routes = HttpRoutes.of[IO] {
            case GET -> Root / "api" / "home" / "" => Ok("ok")
            case req @ POST -> Root / "graphql" / "" =>
              req.as[Json].flatMap { body =>
                val opName = body.hcursor.get[String]("operationName").getOrElse("")
                val vars   = body.hcursor.downField("variables").focus.getOrElse(Json.Null)
                capturedRef.update(_ :+ (opName, vars)) *> {
                  if opName == "problemsetQuestionListV2" then
                    okJson(
                      """{"data":{"problemsetQuestionListV2":{"totalLength":1,"questions":[{"acRate":45.0,"difficulty":"MEDIUM","paidOnly":false,"questionFrontendId":"3","title":"Longest Substring","titleSlug":"longest-substring"}]}}}"""
                    )
                  else
                    okJson(
                      """{"data":{"problemsetQuestionList":{"total":1,"questions":[{"acRate":45.0,"difficulty":"MEDIUM","paidOnly":false,"frontendQuestionId":"3","title":"Longest Substring","titleCn":"无重复字符的最长子串","titleSlug":"longest-substring"}]}}}"""
                    )
                }
              }
          }
          manager  <- HttpClientManager.inMemory(routes.orNotFound)
          lcResult <- LeetCodeApi(CodeDojo.LeetCode, manager, fastPoll).searchChallengesWithKeyword(0, 10, "substring", None)
          cnResult <- LeetCodeApi(CodeDojo.LeetCodeCN, manager, fastPoll).searchChallengesWithKeyword(
            0,
            10,
            "子串",
            Some((LeetCodeSearchOrderBy.FontEndId, OrderDirection.Ascending))
          )
          captured <- capturedRef.get
        } yield {
          lcResult.questions.map(_.titleSlug) shouldBe List("longest-substring")
          cnResult.questions.head.titleCn shouldBe Some("无重复字符的最长子串")
          captured(0)._2.hcursor.get[String]("searchKeyword") shouldBe Right("substring")
          captured(1)._2.hcursor.downField("filters").get[String]("searchKeywords") shouldBe Right("子串")
          captured(1)._2.hcursor.downField("filters").get[String]("orderBy") shouldBe Right("FRONTEND_ID")
        }
      }

      "getQuestionData decodes full question metadata, snippets, tags, and example testcases, and rejects missing question payload" in {
        val questionFixture =
          """{
            |  "data": {
            |    "question": {
            |      "questionId": "1",
            |      "frontendQuestionId": "1",
            |      "title": "Two Sum",
            |      "titleSlug": "two-sum",
            |      "content": "<p>Given an array of integers <code>nums</code>...</p>",
            |      "translatedTitle": "两数之和",
            |      "translatedContent": "<p>给定一个整数数组...</p>",
            |      "isPaidOnly": false,
            |      "difficulty": "Easy",
            |      "likes": 55000,
            |      "dislikes": 1800,
            |      "isLiked": true,
            |      "similarQuestions": "[{\"title\":\"3Sum\",\"titleSlug\":\"3sum\"}]",
            |      "exampleTestcaseList": ["[2,7,11,15]\n9", "[3,2,4]\n6"],
            |      "topicTags": [{"name":"Array","slug":"array","translatedName":"数组"}],
            |      "codeSnippets": [
            |        {"lang":"Scala","langSlug":"scala","code":"object Solution { def twoSum(nums: Array[Int], target: Int): Array[Int] = ??? }"},
            |        {"lang":"Go","langSlug":"golang","code":"func twoSum(nums []int, target int) []int { return nil }"}
            |      ],
            |      "hints": ["Use a hash map for O(n) lookup."],
            |      "status": "ac",
            |      "testCase": "[2,7,11,15]\n9",
            |      "metaData": "{\"name\":\"twoSum\"}"
            |    }
            |  }
            |}""".stripMargin

        val routes = HttpRoutes.of[IO] {
          case GET -> Root / "api" / "home" / "" => Ok("ok")
          case req @ POST -> Root / "graphql" / "" =>
            req.as[Json].flatMap { body =>
              val slug = body.hcursor.downField("variables").get[String]("titleSlug").getOrElse("")
              if slug == "two-sum" then okJson(questionFixture)
              else okJson("""{"data":{}}""")
            }
        }

        for {
          manager <- HttpClientManager.inMemory(routes.orNotFound)
          api      = LeetCodeApi(CodeDojo.LeetCodeCN, manager, fastPoll)
          q       <- api.getQuestionData("two-sum")
          missing <- api.getQuestionData("does-not-exist").attempt
        } yield {
          q.questionId shouldBe "1"
          q.title shouldBe "Two Sum"
          q.translatedTitle shouldBe Some("两数之和")
          q.exampleTestcaseList shouldBe List("[2,7,11,15]\n9", "[3,2,4]\n6")
          q.topicTags shouldBe List(LeetCodeQuestionTopicTag("Array", "array", Some("数组")))
          q.codeSnippets.map(_.langSlug) shouldBe List("scala", "golang")
          q.hints shouldBe List("Use a hash map for O(n) lookup.")
          missing.left.toOption.value shouldBe ApiError.InvalidContent(
            CodeDojo.LeetCodeCN,
            "can not find 'data.question' in json"
          )
        }
      }
    }

    "solution tags and solution articles" - {
      "supports both LeetCode UGC and LeetCodeCN solution tags, article search, and article detail endpoints" in {
        val articleJson =
          """{
            |  "uuid": "uuid-1",
            |  "title": "HashMap O(n) Solution",
            |  "slug": "hashmap-on-solution",
            |  "hasVideo": false,
            |  "reactions": [{"count": 42, "reactionType": "UPVOTE"}],
            |  "tags": [{"name": "Hash Table", "nameTranslated": "哈希表", "slug": "hash-table", "tagType": "KNOWLEDGE"}],
            |  "createdAt": "2026-01-01T00:00:00Z",
            |  "author": {
            |    "username": "alice",
            |    "certificationLevel": "NORMAL",
            |    "userAvatar": {"userAvatar": "https://cdn.example.com/alice.png"},
            |    "userSlug": "alice-slug",
            |    "realName": {"realName": "Alice"}
            |  },
            |  "summary": "Single pass hash map",
            |  "topic": {"id": 1001, "commentCount": 5},
            |  "byLeetcode": false,
            |  "isMyFavorite": true,
            |  "chargeType": "FREE",
            |  "isEditorsPick": true,
            |  "hitCount": 900,
            |  "videosInfo": []
            |}""".stripMargin

        val fullArticleJson =
          """{
            |  "uuid": "uuid-1",
            |  "title": "HashMap O(n) Solution",
            |  "content": "## Approach\nStore complements in a map.",
            |  "slug": "hashmap-on-solution",
            |  "chargeType": "FREE",
            |  "reactions": [{"count": 42, "reactionType": "UPVOTE"}],
            |  "tags": [{"name": "Hash Table", "slug": "hash-table"}],
            |  "createdAt": "2026-01-01T00:00:00Z",
            |  "author": {
            |    "username": "alice",
            |    "certificationLevel": "NORMAL",
            |    "userAvatar": "https://cdn.example.com/alice.png",
            |    "userSlug": "alice-slug",
            |    "realName": "Alice"
            |  },
            |  "topic": {"id": 1001, "commentCount": 5},
            |  "hitCount": 900
            |}""".stripMargin

        val routes = HttpRoutes.of[IO] {
          case GET -> Root / "api" / "home" / "" => Ok("ok")
          case req @ POST -> Root / "graphql" / "" =>
            req.as[Json].flatMap { body =>
              body.hcursor.get[String]("operationName").getOrElse("") match {
                case "ugcArticleSolutionTags" =>
                  okJson(
                    """{"data":{"ugcArticleSolutionTags":{"languageTags":[{"name":"Scala","nameTranslated":null,"slug":"scala"}],"knowledgeTags":[{"name":"Hash Table","nameTranslated":null,"slug":"hash-table"}]}}}"""
                  )
                case "solutionTags" =>
                  okJson(
                    """{"data":{"solutionTags":{"languageTags":[{"name":"Scala","nameTranslated":"Scala","slug":"scala"}],"knowledgeTags":[{"name":"Hash Table","nameTranslated":"哈希表","slug":"hash-table"}]}}}"""
                  )
                case "ugcArticleSolutionArticles" =>
                  okJson(s"""{"data":{"ugcArticleSolutionArticles":{"totalNum":1,"edges":[{"node":$articleJson}]}}}""")
                case "questionTopicsList" =>
                  okJson(s"""{"data":{"questionSolutionArticles":{"totalNum":1,"edges":[{"node":$articleJson}]}}}""")
                case "ugcArticleSolutionArticle" =>
                  okJson(s"""{"data":{"ugcArticleSolutionArticle":$fullArticleJson}}""")
                case "discussTopic" =>
                  okJson(s"""{"data":{"solutionArticle":$fullArticleJson}}""")
                case other =>
                  BadRequest(s"unexpected op $other")
              }
            }
        }

        for {
          manager   <- HttpClientManager.inMemory(routes.orNotFound)
          lcApi      = LeetCodeApi(CodeDojo.LeetCode, manager, fastPoll)
          cnApi      = LeetCodeApi(CodeDojo.LeetCodeCN, manager, fastPoll)
          lcTags    <- lcApi.getSolutionTags("two-sum")
          cnTags    <- cnApi.getSolutionTags("two-sum")
          lcList    <- lcApi.searchQuestionSolutionArticles(0, 10, "two-sum", LeetCodeQuestionSolutionArticlesOrderBy.Oldest, Some("hash"), List("scala"))
          cnList    <- cnApi.searchQuestionSolutionArticles(0, 10, "two-sum", LeetCodeQuestionSolutionArticlesOrderBy.Newest, None, Nil)
          lcArticle <- lcApi.getSolutionArticle("hashmap-on-solution")
          cnArticle <- cnApi.getSolutionArticle("hashmap-on-solution")
        } yield {
          lcTags.languageTags.map(_.slug) shouldBe List("scala")
          cnTags.knowledgeTags.head.nameTranslated shouldBe Some("哈希表")

          lcList.totalNum shouldBe 1
          lcList.edges.head.node.author.userAvatar shouldBe "https://cdn.example.com/alice.png"
          lcList.edges.head.node.author.realName shouldBe "Alice"
          lcList.edges.head.node.upVote shouldBe Some(42)

          cnList.totalNum shouldBe 1
          cnList.edges.head.node.slug shouldBe "hashmap-on-solution"

          lcArticle.content should include("Store complements in a map.")
          cnArticle.topic shouldBe LeetCodeQuestionSolutionArticleTopic(1001, 5)
        }
      }
    }

    "code evaluation, submission, and contest submission polling streams" - {
      "runAnswer posts interpret_solution with mapped language and streams Started -> Pending -> Success" in {
        for {
          runReqRef    <- Ref.of[IO, Option[(Json, String)]](None)
          pollCountRef <- Ref.of[IO, Int](0)
          routes = HttpRoutes.of[IO] {
            case GET -> Root / "api" / "home" / "" =>
              Ok("ok").map(_.addCookie(ResponseCookie("csrftoken", "csrf-run")))
            case req @ POST -> Root / "problems" / "two-sum" / "interpret_solution" / "" =>
              val csrf = req.headers.get(CIString("x-csrftoken")).map(_.head.value).getOrElse("")
              req.as[Json].flatMap { body =>
                runReqRef.set(Some((body, csrf))) *>
                  okJson("""{"interpret_id":"runcode_12345","test_case":"[2,7,11,15]\n9"}""")
              }
            case GET -> Root / "submissions" / "detail" / "runcode_12345" / "check" / "" =>
              pollCountRef.modify(n => (n + 1, n + 1)).flatMap {
                case 1 => okJson("""{"state":"STARTED"}""")
                case 2 => okJson("""{"state":"PENDING"}""")
                case _ =>
                  okJson(
                    """{
                      |  "state": "SUCCESS",
                      |  "status_code": 10,
                      |  "run_success": true,
                      |  "correct_answer": true,
                      |  "compare_result": "1",
                      |  "full_compile_error": null,
                      |  "status_runtime": "4 ms",
                      |  "memory": 4200000,
                      |  "code_answer": ["[0,1]"],
                      |  "expected_code_answer": ["[0,1]"],
                      |  "task_finish_time": 1713614400000,
                      |  "task_name": "judger.runcodetask.RunCode",
                      |  "status_msg": "Accepted",
                      |  "total_correct": 1,
                      |  "total_testcases": 1,
                      |  "submission_id": "runcode_12345",
                      |  "status_memory": "4.2 MB",
                      |  "pretty_lang": "Go"
                      |}""".stripMargin
                  )
              }
          }
          store <- CookieStore.inMemory(
            Map(CodeDojo.LeetCode.domain -> List(new HttpCookie("LEETCODE_SESSION", "sess-run")))
          )
          api = LeetCodeApi(CodeDojo.LeetCode, Client.fromHttpApp(routes.orNotFound), store, fastPoll)
          results <- api
            .runAnswer("1", "two-sum", "[2,7,11,15]\n9", Language.GO, LanguageVersion.AnyVersion, "func twoSum() {}")
            .compile
            .toList
          captured <- runReqRef.get
        } yield {
          val (reqBody, csrf) = captured.value
          csrf shouldBe "csrf-run"
          reqBody.hcursor.get[String]("lang") shouldBe Right("golang")
          reqBody.hcursor.get[String]("question_id") shouldBe Right("1")
          reqBody.hcursor.get[String]("data_input") shouldBe Right("[2,7,11,15]\n9")
          reqBody.hcursor.get[String]("typed_code") shouldBe Right("func twoSum() {}")

          results should have size 3
          results(0) shouldBe LeetCodeRunResult.Started("STARTED")
          results(1) shouldBe LeetCodeRunResult.Pending("PENDING")
          val finalRes = results(2).asInstanceOf[LeetCodeRunResult.Success]
          finalRes.statusMsg shouldBe "Accepted"
          finalRes.correctAnswer shouldBe Some(true)
          finalRes.codeAnswer shouldBe List("[0,1]")
        }
      }

      "submitAnswer posts submission, attaches submissionId to Started/Pending events, and terminates on Success" in {
        for {
          submitReqRef <- Ref.of[IO, Option[Json]](None)
          pollCountRef <- Ref.of[IO, Int](0)
          routes = HttpRoutes.of[IO] {
            case GET -> Root / "api" / "home" / "" =>
              Ok("ok").map(_.addCookie(ResponseCookie("csrftoken", "csrf-submit")))
            case req @ POST -> Root / "problems" / "two-sum" / "submit" / "" =>
              req.as[Json].flatMap { body =>
                submitReqRef.set(Some(body)) *>
                  okJson("""{"submission_id": 987654}""")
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
                      |  "memory_percentile": 84.0,
                      |  "pretty_lang": "Python3"
                      |}""".stripMargin
                  )
              }
          }
          manager <- HttpClientManager.inMemory(routes.orNotFound)
          api      = LeetCodeApi(CodeDojo.LeetCodeCN, manager, fastPoll)
          results <- api
            .submitAnswer("1", "two-sum", Language.Python, LanguageVersion.SpecificVersion("3"), "class Solution: pass")
            .compile
            .toList
          reqBody <- submitReqRef.get
        } yield {
          reqBody.value.hcursor.get[String]("lang") shouldBe Right("python3")
          reqBody.value.hcursor.get[String]("question_id") shouldBe Right("1")
          reqBody.value.hcursor.get[String]("typed_code") shouldBe Right("class Solution: pass")

          results should have size 3
          results(0) shouldBe LeetCodeSubmitAnswerResult.Started("987654", "STARTED")
          results(1) shouldBe LeetCodeSubmitAnswerResult.Pending("987654", "PENDING")
          val finalRes = results(2).asInstanceOf[LeetCodeSubmitAnswerResult.Success]
          finalRes.submissionId shouldBe "987654"
          finalRes.statusMsg shouldBe "Accepted"
          finalRes.runtimePercentile shouldBe Some(92.5f)
          finalRes.memoryPercentile shouldBe Some(84.0f)
          finalRes.totalCorrect shouldBe Some(63)
          finalRes.totalTestcases shouldBe Some(63)
        }
      }

      "submitContestAnswer posts to the contest endpoint and streams verdict diagnostics" in {
        for {
          pollCountRef <- Ref.of[IO, Int](0)
          routes = HttpRoutes.of[IO] {
            case GET -> Root / "api" / "home" / "" =>
              Ok("ok").map(_.addCookie(ResponseCookie("csrftoken", "csrf-contest")))
            case POST -> Root / "contest" / "api" / "weekly-contest-400" / "problems" / "two-sum" / "submit" / "" =>
              okJson("""{"submission_id": 555001}""")
            case GET -> Root / "submissions" / "detail" / "555001" / "check" / "" =>
              pollCountRef.modify(n => (n + 1, n + 1)).flatMap {
                case 1 => okJson("""{"state":"PENDING"}""")
                case _ =>
                  okJson(
                    """{
                      |  "status_code": 11,
                      |  "lang": "pythondata",
                      |  "run_success": true,
                      |  "status_runtime": "N/A",
                      |  "memory": 0,
                      |  "question_id": "1",
                      |  "code_output": "[1,0]",
                      |  "expected_output": "[0,1]",
                      |  "last_testcase": "[2,7,11,15]\n9",
                      |  "task_finish_time": 1713614500000,
                      |  "task_name": "judger.judgetask.Judge",
                      |  "finished": true,
                      |  "status_msg": "Wrong Answer",
                      |  "state": "SUCCESS",
                      |  "total_correct": 12,
                      |  "total_testcases": 63,
                      |  "submission_id": "555001",
                      |  "runtime_percentile": null,
                      |  "status_memory": "N/A",
                      |  "memory_percentile": null,
                      |  "pretty_lang": "Pandas"
                      |}""".stripMargin
                  )
              }
          }
          manager <- HttpClientManager.inMemory(routes.orNotFound)
          api      = LeetCodeApi(CodeDojo.LeetCode, manager, fastPoll)
          results <- api
            .submitContestAnswer(
              "1",
              "two-sum",
              "weekly-contest-400",
              Language.Pandas,
              LanguageVersion.AnyVersion,
              "import pandas as pd"
            )
            .compile
            .toList
        } yield {
          results should have size 2
          results(0) shouldBe LeetCodeSubmitAnswerResult.Pending("555001", "PENDING")
          val finalRes = results(1).asInstanceOf[LeetCodeSubmitAnswerResult.Success]
          finalRes.statusMsg shouldBe "Wrong Answer"
          finalRes.codeOutput shouldBe Some("[1,0]")
          finalRes.expectedOutput shouldBe Some("[0,1]")
          finalRes.lastTestcase shouldBe Some("[2,7,11,15]\n9")
        }
      }
    }
  }
}
