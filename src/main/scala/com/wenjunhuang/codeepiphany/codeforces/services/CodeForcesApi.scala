package com.wenjunhuang.codeepiphany.codeforces.services

import cats.effect.{ IO, Temporal }
import cats.syntax.all.*
import fs2.Stream
import io.circe.optics.JsonPath
import io.circe.parser.parse
import java.time.{ LocalDateTime, ZoneId }
import java.time.format.DateTimeFormatter
import java.util.Locale
import org.http4s.{ Headers, Method, Uri, UrlForm }
import org.http4s.client.{ Client, UnexpectedStatus }
import org.http4s.client.dsl.Http4sClientDsl
import org.http4s.headers.Referer
import org.http4s.implicits.uri
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import org.typelevel.ci.CIString
import retry.*
import retry.ResultHandler.{ noop, retryOnAllErrors }
import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*
import scodec.bits.ByteVector

import com.intellij.openapi.util.text.StringUtil

import com.wenjunhuang.codeepiphany.codeforces.models.*
import com.wenjunhuang.codeepiphany.codeforces.settings.CodeForcesSettingsConfigurable
import com.wenjunhuang.codeepiphany.model.{ ApiError, CodeDojo, SubmissionResult }
import com.wenjunhuang.codeepiphany.services.http.{ CookieStore, HttpClientManager }
import com.wenjunhuang.codeepiphany.settings.ChallengeSettings.TestCase

trait CodeForcesApi {
  def getAllProblemSets: IO[List[(CodeForcesProblem, CodeForcesProblemStatistics)]]
  def checkLogin(): IO[Boolean]
  def getProblemTags: IO[List[String]]
  def getChallengeData(
    problemsetName: Option[String],
    contestId: Long,
    index: String
  ): IO[Option[CodeForcesChallengeData]]

  def submitAnswer(
    contestId: Long,
    index: String,
    problemsetName: Option[String],
    programTypeId: String,
    code: String,
    getCSRFAndTurnstile: IO[(String, String, String, String)]
  ): Stream[IO, CodeForcesSubmissionResponse]

  def getUserInfo: IO[CodeForcesUserInfo]
}

private final class HttpCodeForcesApi(
  httpClientManager: HttpClientManager,
  pollInterval: FiniteDuration
) extends CodeForcesApi
    with Http4sClientDsl[IO] {
  require(pollInterval >= Duration.Zero, s"pollInterval must be non-negative, got $pollInterval")

  private def useClient[A](fun: Client[IO] => IO[A]): IO[A] = httpClientManager.getClient.use(fun)

  override def getUserInfo: IO[CodeForcesUserInfo] = useClient { client =>
    client.expect[String](uri"https://codeforces.com/settings/general").flatMap { content =>
      Jsoup
        .parse(content)
        .select("div.personal-sidebar")
        .asScala
        .headOption
        .map { element =>
          val username = element.select(".avatar a").get(1).text()
          val avatar = element
            .select("img")
            .get(0)
            .attr("src")
          CodeForcesUserInfo(username, avatar)
        }
        .toRight(ApiError.NotFound(CodeDojo.CodeForces, "User info not found"))
        .liftTo[IO]
    }
  }

  override def getAllProblemSets: IO[List[(CodeForcesProblem, CodeForcesProblemStatistics)]] =
    useClient { client =>
      import org.http4s.circe.CirceEntityCodec.*

      (
        client.expect[CodeForcesProblemResponse](uri"https://codeforces.com/api/problemset.problems").map { response =>
          response.result.problems
            .zip(response.result.problemStatistics)
        },
        client
          .expect[CodeForcesProblemResponse](
            uri"https://codeforces.com/api/problemset.problems?problemsetName=acmsguru"
          )
          .map { response =>
            response.result.problems
              .map(problem => problem.copy(contestId = Some(99999))) // fix contestId for acmsguru
              .zip(response.result.problemStatistics)
          }
      ).parMapN(_ ++ _)
    }

  override def checkLogin(): IO[Boolean] =
    useClient { client =>
      client
        .get(uri"https://codeforces.com/settings/general") { response =>
          response.body.compile.to(ByteVector).flatMap { content =>
            val html = content.decodeUtf8.getOrElse("")
            if Jsoup.parse(html).select("div.userbox").isEmpty then IO.pure(false)
            else IO.pure(true)
          }
        }
        .handleErrorWith { case _: UnexpectedStatus =>
          IO.pure(false)
        }
    }

  override def getProblemTags: IO[List[String]] = useClient { client =>
    client.expect[String](uri"https://codeforces.com/problemset").flatMap { content =>
      IO.delay {
        Jsoup.parse(content).select("label._FilterByTagsFrame_addTagLabel option").asScala.toList.collect {
          case elem
              if elem.hasAttr("value") && StringUtil
                .isNotEmpty(elem.attr("value")) && elem.attr("value") != "combine-tags-by-or" =>
            elem.attr("value")
        }
      }
    }
  }

  private def createChallengeDataUrl(problemsetName: Option[String], contestId: Long, index: String): Uri = {
    problemsetName match
      case None =>
        uri"https://codeforces.com/problemset/problem" / contestId.toString / index
      case Some(name) =>
        uri"https://codeforces.com/problemsets" / name / "problem" / contestId.toString / index
  }

  override def getChallengeData(
    problemsetName: Option[String],
    contestId: Long,
    index: String
  ): IO[Option[CodeForcesChallengeData]] =
    useClient { client =>
      client.expect[String](Method.GET(createChallengeDataUrl(problemsetName, contestId, index))).map { content =>
        val jsoup = Jsoup.parse(content)
        jsoup.select("div#pageContent div.ttypography").asScala.toList.headOption.map { element =>
          val supportedLanguages = jsoup
            .select("select[name=programTypeId] option")
            .asScala
            .toList
            .collect {
              case option if StringUtil.isNotEmpty(option.attr("value")) =>
                CodeForcesSettingsConfigurable.CODEFORCES_LANGUAGES_REVERSE.get(option.attr("value"))
            }
            .collect { case Some(value) => value }
          val inputs          = jsoup.select(".input pre").asScala.toList
          val expectedOutputs = jsoup.select(".output pre").asScala.toList
          val testCases = inputs.zip(expectedOutputs).map { case (input, output) =>
            TestCase(parseMainTestBlock(input), parseMainTestBlock(output))
          }
          CodeForcesChallengeData(
            contestId = contestId,
            index = index,
            description = element.outerHtml(),
            supportedLanguages.toSet,
            testCases = testCases
          )
        }
      }
    }

  private def parseMainTestBlock(block: Element): String = {
    block.select(".test-example-line").asScala.toList match {
      case Nil => StringUtil.unescapeXmlEntities(block.html()).replace("<br>", "\n")
      case lines =>
        lines.filter { line =>
          val l = line.select(".test-example-line, br").asScala.filterNot(_ == line)
          l.isEmpty
        }.map { el =>
          StringUtil.unescapeXmlEntities(el.html())
        }.mkString("\n")
    }
  }

  private def extractSubmissionResult(content: String): IO[CodeForcesSubmissionResponse] = {
    IO.delay {
      val parsed = Jsoup.parse(content)
      parsed
        .select("div.shiftUp > span.error")
        .not("[style]")
        .asScala
        .headOption match
        case Some(element) =>
          throw ApiError.BadRequest(CodeDojo.CodeForces, StringUtil.trim(element.text()))
        case _ =>
          parsed.select("div.datatable table tr[data-submission-id]").asScala.toList.headOption match {
            case Some(element) =>
              val tdList = element
                .select("td")
                .asScala
                .toList
              tdList match
                case num :: when :: who :: problem :: lang :: verdict :: time :: memory :: Nil =>
                  val (problemContestIdIndex, problemName) = StringUtil.trim(problem.text()).split("-", 2) match
                    case Array(id, name) => (StringUtil.trim(id), StringUtil.trim(name))
                    case Array(name)     => ("", StringUtil.trim(name))

                  CodeForcesSubmissionResponse(
                    submissionId = StringUtil.trim(num.text()).toLong,
                    when = parseDateTime(when.text()),
                    who = StringUtil.trim(who.text()),
                    problemContestIdIndex = problemContestIdIndex,
                    problemName = problemName,
                    lang = lang.text(),
                    verdict = verdict.text(),
                    time = time.text(),
                    memory = memory.text(),
                    result = SubmissionResult.Processing,
                    message = ""
                  )
                case _ =>
                  throw ApiError.InvalidContent(CodeDojo.CodeForces, "Failed to extract submission result table")
            case None => throw ApiError.InvalidContent(CodeDojo.CodeForces, "Failed to extract submission result")
          }
    }
  }

  private def parseDateTime(dateTime: String): LocalDateTime =
    LocalDateTime
      .parse(dateTime, DateTimeFormatter.ofPattern("MMM/dd/yyyy HH:mm", Locale.ENGLISH))
      .atZone(ZoneId.of("UTC+3"))
      .toLocalDateTime

  private def getSubmitAnswerResult(
    oldResponse: CodeForcesSubmissionResponse,
    csrfToken: String
  ): IO[CodeForcesSubmissionResponse] =
    useClient { client =>
      client
        .expect[String](
          Method
            .POST(
              uri"https://codeforces.com/data/submitSource"
                .withQueryParam("rv", f"${scala.util.Random.nextLong()}%016x".substring(0, 9)),
              headers = Headers(
                Referer(
                  Uri.unsafeFromString(
                    s"https://${CodeDojo.CodeForces.domain}/contest/${oldResponse.problemContestIdIndex}/my"
                  )
                ),
                "x-csrf-token" -> csrfToken
              )
            )
            .withEntity(UrlForm("submissionId" -> oldResponse.submissionId.toString, "csrf_token" -> csrfToken))
        )
        .flatMap { content =>
          parse(content)
            .leftMap(e => ApiError.InvalidContent(CodeDojo.CodeForces, e.getMessage))
            .map { json =>
              JsonPath.root.verdict.string.getOption(json).map(CIString(_)) match {
                case Some(verdict) if verdict.contains(CIString("Accepted")) =>
                  oldResponse.copy(result = SubmissionResult.Success)
                case Some(verdict) if verdict.contains(CIString("Running")) =>
                  oldResponse.copy(result = SubmissionResult.Processing)
                case Some(verdict) =>
                  val msg = JsonPath.root
                    .selectDynamic("checkerStdoutAndStderr#1")
                    .string
                    .getOption(json)
                    .filter(StringUtil.isNotEmpty)
                  verdict match {
                    case v if v.contains(CIString("Wrong answer")) =>
                      oldResponse.copy(
                        result = SubmissionResult.Failure,
                        message = msg.getOrElse(SubmissionResult.Failure.show)
                      )
                    case v if v.contains(CIString("Compilation error")) =>
                      oldResponse.copy(
                        result = SubmissionResult.CompilationError,
                        message = msg.getOrElse(SubmissionResult.CompilationError.show)
                      )
                    case v if v.contains(CIString("Time limit exceeded")) =>
                      oldResponse.copy(
                        result = SubmissionResult.Timeout,
                        message = msg.getOrElse(SubmissionResult.Timeout.show)
                      )
                    case v if v.contains(CIString("Runtime error")) =>
                      oldResponse.copy(
                        result = SubmissionResult.RuntimeError,
                        message = msg.getOrElse(SubmissionResult.RuntimeError.show)
                      )
                    case _ =>
                      oldResponse
                  }
                case None => oldResponse
              }
            }
            .liftTo[IO]
        }
    }

  override def submitAnswer(
    contestId: Long,
    index: String,
    problemsetName: Option[String],
    programTypeId: String,
    code: String,
    getCSRFAndTurnstile: IO[(String, String, String, String)]
  ): Stream[IO, CodeForcesSubmissionResponse] =
    Stream
      .eval(getCSRFAndTurnstile)
      .evalMap { case (csrfToken, turnstile, ftaa, bfaa) =>
        useClient { client =>
          client
            .expect[String](
              Method
                .POST(problemsetName match {
                  case None =>
                    Uri.unsafeFromString(s"https://${CodeDojo.CodeForces.domain}/problemset/submit")
                  case Some(value) =>
                    Uri.unsafeFromString(s"https://${CodeDojo.CodeForces.domain}/problemsets/$value/submit")
                })
                .withEntity(
                  UrlForm(
                    "turnstileToken"        -> turnstile,
                    "cf-turnstile-response" -> turnstile,
                    "csrf_token"            -> csrfToken,
                    "ftaa"                  -> ftaa,
                    "bfaa"                  -> bfaa,
                    "action"                -> "submitSolutionFormSubmitted",
                    "contestId"             -> contestId.toString,
                    "submittedProblemIndex" -> index,
                    "programTypeId"         -> programTypeId,
                    "source"                -> code,
                    "tabSize"               -> "4",
                    "sourceFile"            -> "",
                    "_tta"                  -> "460"
                  )
                )
            )
            .flatMap(extractSubmissionResult)
            .map((csrfToken, _))
        }
      }
      .flatMap { case (csrfToken, response) =>
        Stream
          .repeatEval(Temporal[IO].sleep(pollInterval))
          .evalScan(response) { (lastResponse, _) =>
            retryingOnErrors(getSubmitAnswerResult(lastResponse, csrfToken))(
              RetryPolicies.exponentialBackoff(pollInterval),
              retryOnAllErrors(noop)
            )
          }
          .flatMap { response =>
            response.result match
              case SubmissionResult.Processing => Stream(Option(response).widen)
              case _                           => Stream(Option(response).widen, None)
          }
          .unNoneTerminate
      }
}

object CodeForcesApi extends CodeForcesApi {
  val DefaultPollInterval: FiniteDuration = 2.seconds

  private lazy val defaultInstance: CodeForcesApi = apply(HttpClientManager)

  def apply(httpClientManager: HttpClientManager): CodeForcesApi =
    apply(httpClientManager, DefaultPollInterval)

  def apply(httpClientManager: HttpClientManager, pollInterval: FiniteDuration): CodeForcesApi =
    new HttpCodeForcesApi(httpClientManager, pollInterval)

  def apply(client: Client[IO], cookieStore: CookieStore): CodeForcesApi =
    apply(client, cookieStore, DefaultPollInterval)

  def apply(client: Client[IO], cookieStore: CookieStore, pollInterval: FiniteDuration): CodeForcesApi =
    apply(HttpClientManager.fromClient(client, cookieStore), pollInterval)

  override def getAllProblemSets: IO[List[(CodeForcesProblem, CodeForcesProblemStatistics)]] =
    defaultInstance.getAllProblemSets

  override def checkLogin(): IO[Boolean] =
    defaultInstance.checkLogin()

  override def getProblemTags: IO[List[String]] =
    defaultInstance.getProblemTags

  override def getChallengeData(
    problemsetName: Option[String],
    contestId: Long,
    index: String
  ): IO[Option[CodeForcesChallengeData]] =
    defaultInstance.getChallengeData(problemsetName, contestId, index)

  override def submitAnswer(
    contestId: Long,
    index: String,
    problemsetName: Option[String],
    programTypeId: String,
    code: String,
    getCSRFAndTurnstile: IO[(String, String, String, String)]
  ): Stream[IO, CodeForcesSubmissionResponse] =
    defaultInstance.submitAnswer(contestId, index, problemsetName, programTypeId, code, getCSRFAndTurnstile)

  override def getUserInfo: IO[CodeForcesUserInfo] =
    defaultInstance.getUserInfo
}
