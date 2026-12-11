package com.wenjunhuang.codeepiphany.luogu.services

import cats.effect.{ IO, Temporal }
import cats.syntax.all.*
import com.vladsch.flexmark.ext.tables.TablesExtension
import com.vladsch.flexmark.html.HtmlRenderer
import com.vladsch.flexmark.parser.Parser
import com.vladsch.flexmark.util.data.MutableDataSet
import com.wenjunhuang.codeepiphany.luogu.models.*
import com.wenjunhuang.codeepiphany.luogu.settings.LuoGuSettingsConfigurable.LUOGU_LANGUAGES_REVERSE
import com.wenjunhuang.codeepiphany.model.{ CodeDojo, OrderDirection, SubmissionResult }
import com.wenjunhuang.codeepiphany.services.http.{ CookieStore, HttpClientManager }
import com.wenjunhuang.codeepiphany.settings.ChallengeSettings
import fs2.Stream
import io.circe.Json
import io.circe.optics.JsonPath
import io.circe.parser.*
import io.circe.syntax.*
import org.http4s.client.dsl.Http4sClientDsl
import org.http4s.client.{ Client, UnexpectedStatus }
import org.http4s.headers.Referer
import org.http4s.implicits.uri
import org.http4s.{ Headers, Method, Uri }
import org.jsoup.Jsoup
import retry.*
import retry.ResultHandler.{ noop, retryOnAllErrors }
import scodec.bits.ByteVector

import java.net.HttpCookie
import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*

enum AnswerCaptcha {
  case YiDun(code: String, state: String)
  case Image(captchaImage: ByteVector)
}

trait LuoGuApi {
  def checkLogin(): IO[Boolean]
  def getUserInfo: IO[LuoGuUserInfo]
  def searchChallenges(
    difficulties: Option[LuoGuDifficulty],
    luoguType: Option[LuoGuQuestionBank],
    tags: List[LuoGuTag],
    keyword: Option[String],
    orderBy: Option[(LuoGuSearchOrderBy, OrderDirection)],
    page: Int
  ): IO[(Int, List[LuoGuChallengeItem])]

  def getChallengeData(pid: String): IO[LuoGuChallengeData]

  def submitAnswer(
    pid: String,
    langId: String,
    code: String,
    captchaNeeded: AnswerCaptcha => IO[String]
  ): Stream[IO, LuoGuSubmissionResponse]
}

private final class HttpLuoGuApi(
  httpClientManager: HttpClientManager,
  pollInterval: FiniteDuration
) extends LuoGuApi
    with Http4sClientDsl[IO] {
  require(pollInterval >= Duration.Zero, s"pollInterval must be non-negative, got $pollInterval")

  private val C3vkRegex              = """(?s:.*C3VK=(\w+);.*)""".r
  private val MaxAntiCrawlerAttempts = 5

  private def useClient[A](fun: Client[IO] => IO[A]): IO[A] = httpClientManager.getClient.use(fun)

  private def commonHeaders(csrfToken: String): Headers =
    Headers("x-csrf-token" -> csrfToken, "x-requested-with" -> "XMLHttpRequest")

  private def addIf(uri: Uri, cond: Boolean)(f: Uri => Uri): Uri =
    if cond then f(uri) else uri

  private def addOpt[A](uri: Uri, opt: Option[A])(f: (Uri, A) => Uri): Uri =
    opt.fold(uri)(a => f(uri, a))

  private def getCSRFTokenAndPassAntiCrawler: IO[String] = {
    def loop(remainingAttempts: Int): IO[String] =
      useClient { client =>
        client.expect[String](Uri.unsafeFromString("https://www.luogu.com.cn/")).flatMap { html =>
          html match {
            case C3vkRegex(c3vk) =>
              if remainingAttempts <= 0 then
                IO.raiseError(new IllegalStateException("Exceeded maximum LuoGu C3VK anti-crawler attempts"))
              else
                // 防爬机制
                httpClientManager.updateCookiesForHost(CodeDojo.LuoGu.domain, List(new HttpCookie("C3VK", c3vk)))
                  *> loop(remainingAttempts - 1)
            case _ =>
              IO.delay {
                val document = Jsoup.parse(html)
                document.select("meta[name=csrf-token]").attr("content")
              }
          }
        }
      }

    loop(MaxAntiCrawlerAttempts)
  }

  override def checkLogin(): IO[Boolean] = useClient { client =>
    getCSRFTokenAndPassAntiCrawler.flatMap { _ =>
      client
        .expect[String](Uri.unsafeFromString("https://www.luogu.com.cn/user/setting?_contentOnly=1"))
        .map { html =>
          val doc   = Jsoup.parse(html)
          val title = doc.select("title").text()
          if title == "用户设置 - 洛谷" || title == "Welcome - Luogu Spilopelia" then true
          else !doc.select("#app > h1").asScala.headOption.exists(_.text().contains("401"))
        }
        .handleErrorWith { case _: UnexpectedStatus =>
          IO.pure(false)
        }
    }
  }

  private def makeDescriptionHtml(json: Json): String = {
    // 提取并处理 LaTeX 公式
    def processLatex(text: String): String = {
      val latexRegex = """\$\$([\s\S]*?)\$\$""".r
      latexRegex.replaceAllIn(
        text,
        m => {
          val latex = m
            .group(1)
            .replace("\\\\", "DOUBLE_BACKSLASH") // 保护双反斜杠
            .replace("\\", "SINGLE_BACKSLASH")   // 保护单反斜杠
          // 保护 LaTeX 公式，避免被 flexmark 处理
          s"<pre class='latex'>$latex</pre>"
        }
      )
    }

    val problemTitle = JsonPath.root.data.problem.name.string
      .getOption(json)
      .orElse(JsonPath.root.data.problem.title.string.getOption(json))
      .getOrElse("")
    val title =
      s"# ${JsonPath.root.data.problem.pid.string.getOption(json).getOrElse("")} $problemTitle"
    val description =
      s"## 题目描述\n\n${processLatex(JsonPath.root.data.problem.content.description.string.getOption(json).getOrElse(""))}"
    val formatI =
      s"## 输入格式\n\n${processLatex(JsonPath.root.data.problem.content.formatI.string.getOption(json).getOrElse(""))}"
    val formatO =
      s"## 输出格式\n\n${processLatex(JsonPath.root.data.problem.content.formatO.string.getOption(json).getOrElse(""))}"
    val hint =
      s"## 说明/提示\n\n${processLatex(JsonPath.root.data.problem.content.hint.string.getOption(json).getOrElse(""))}"
    val translation = JsonPath.root.data.problem.translation.string.getOption(json).getOrElse("") match {
      case "" => ""
      case t  => s"## 题意翻译\n\n${processLatex(t)}"
    }
    val limits = JsonPath.root.data.problem.limits.time.arr
      .getOption(json)
      .map(_.toList)
      .zip(JsonPath.root.data.problem.limits.memory.arr.getOption(json).map(_.toList))
      .map(it => it._1.zip(it._2))
      .getOrElse(List.empty) match {
      case (time, memory) :: _ =>
        s"## 时间限制\n\n${time.asNumber.map(_.toDouble / 1000).getOrElse(0)}s\n\n## 内存限制\n\n${memory.asNumber.map(_.toDouble / 1024).getOrElse(0)}MB"
      case _ => ""
    }

    val samples =
      JsonPath.root.data.problem.samples.arr
        .getOption(json)
        .map(_.toList)
        .getOrElse(List.empty)
        .zipWithIndex
        .map { case (sample, index) =>
          sample.as[List[String]].getOrElse(List.empty) match
            case input :: output :: Nil =>
              s"## 样例${index + 1}\n\n#### 输入\n\n```\n$input\n```\n\n#### 输出\n\n```\n$output\n```"
            case _ => ""
        }
        .mkString("\n")
    val markdown = s"$title\n\n$limits\n\n$description\n\n$formatI\n\n$formatO\n\n$translation\n\n$samples\n\n$hint"
    val options  = new MutableDataSet()
    options.set(Parser.EXTENSIONS, List(TablesExtension.create()).asJava)
    val parser   = Parser.builder(options).build()
    val renderer = HtmlRenderer.builder(options).build()
    val document = parser.parse(markdown)
    val html     = renderer.render(document)

    // 恢复 LaTeX 公式
    val latexPattern = """<pre class='latex'>([\s\S]*?)</pre>""".r
    val processedHtml = latexPattern.replaceAllIn(
      html,
      m => {
        val content = m.group(1)
        // 再恢复单反斜杠
        val withSingleBackslash = content.replace("DOUBLE_BACKSLASH", "\\\\").replace("SINGLE_BACKSLASH", "\\")
        // 添加 $$ 分隔符，使用 Regex.quoteReplacement 来转义 $
        java.util.regex.Matcher.quoteReplacement(s"$$$$$withSingleBackslash$$$$")
      }
    )
    processedHtml
  }

  override def getChallengeData(pid: String): IO[LuoGuChallengeData] =
    getCSRFTokenAndPassAntiCrawler.flatMap { csrfToken =>
      useClient { client =>
        client
          .expect[String](Method.GET(uri"https://www.luogu.com.cn/problem" / pid, commonHeaders(csrfToken)))
          .flatMap { html =>
            val doc         = Jsoup.parse(html)
            val jsonContent = doc.select("script#lentille-context[type=\"application/json\"]").html()
            parse(jsonContent).flatMap { json =>
              val description = makeDescriptionHtml(json)
              (
                JsonPath.root.data.problem.pid.string.getOption(json),
                JsonPath.root.data.problem.name.string
                  .getOption(json)
                  .orElse(JsonPath.root.data.problem.title.string.getOption(json)),
                JsonPath.root.data.problem.acceptLanguages.as[List[Int]].getOption(json),
                JsonPath.root.data.problem.samples.arr.getOption(json)
              ).mapN { (pid, name, acceptLanguages, samples) =>
                LuoGuChallengeData(
                  pid,
                  name,
                  description,
                  acceptLanguages
                    .map(_.toString)
                    .collect {
                      case v if LUOGU_LANGUAGES_REVERSE.contains(v) => LUOGU_LANGUAGES_REVERSE(v)
                    }
                    .toSet,
                  samples
                    .map(_.as[List[String]].getOrElse(List.empty))
                    .collect { case input :: output :: Nil =>
                      ChallengeSettings.TestCase(input, output)
                    }
                    .toList
                )
              }.toRight(new Exception("Failed to parse challenge data"))
            }.liftTo[IO]
          }
      }
    }

  override def getUserInfo: IO[LuoGuUserInfo] =
    getCSRFTokenAndPassAntiCrawler.flatMap { csrfToken =>
      useClient { client =>
        client
          .expect[String](
            Method.GET(
              Uri.unsafeFromString("https://www.luogu.com.cn/user/setting?_contentOnly=1"),
              commonHeaders(csrfToken)
            )
          )
          .flatMap { html =>
            val doc     = Jsoup.parse(html)
            val jsonStr = doc.select("#lentille\\-context").html()
            parse(jsonStr).flatMap { json =>
              (
                JsonPath.root.user.uid.int.getOption(json),
                JsonPath.root.user.name.string.getOption(json),
                JsonPath.root.user.avatar.string.getOption(json)
              )
                .mapN((uid, name, avatar) => LuoGuUserInfo(uid.toString, name, avatar))
                .toRight(new Exception("Failed to parse json"))
            }.liftTo[IO]
          }
      }
    }

  override def searchChallenges(
    difficulties: Option[LuoGuDifficulty],
    luoguType: Option[LuoGuQuestionBank],
    tags: List[LuoGuTag],
    keyword: Option[String],
    orderBy: Option[(LuoGuSearchOrderBy, OrderDirection)],
    page: Int
  ): IO[(Int, List[LuoGuChallengeItem])] = useClient { client =>
    getCSRFTokenAndPassAntiCrawler.flatMap { csrfToken =>
      val baseQuery = uri"https://www.luogu.com.cn/problem/list"
        .withQueryParam("page", page)
        .withQueryParam("_contentOnly", "1")
      val withDifficulty = addOpt(baseQuery, difficulties)((u, d) => u.withQueryParam("difficulty", d.value.toString))
      val withType       = addOpt(withDifficulty, luoguType)((u, t) => u.withQueryParam("type", t.value))
      val withTags       = addIf(withType, tags.nonEmpty)(_.withQueryParam("tag", tags.map(_.id).mkString(",")))
      val query          = addOpt(withTags, keyword.filter(_.nonEmpty))((u, k) => u.withQueryParam("keyword", k))

      client
        .expect[String](
          Method.GET(
            orderBy.foldLeft(query) { case (uri, (orderBy, direction)) => orderBy.createOrderBy(uri, direction) },
            commonHeaders(csrfToken)
          )
        )
        .flatMap { html =>
          Jsoup.parse(html).select("script#lentille-context[type=\"application/json\"]").html() match
            case "" => IO.raiseError(new Exception("Failed to find JSON context in HTML"))
            case content =>
              parse(content).flatMap { json =>
                (
                  JsonPath.root.data.problems.count.int.getOption(json),
                  JsonPath.root.data.problems.result.json.getOption(json)
                ).flatMapN { (count, problems) => Option((count, problems)) }
                  .toRight(new Exception("Failed to parse json"))
                  .flatMap { case (count, problems) =>
                    problems.as[List[LuoGuChallengeItem]].map((count, _))
                  }
              }.liftTo[IO]
        }
    }
  }

  private def postAnswer(
    pid: String,
    langId: String,
    code: String,
    captcha: Option[String],
    captchaNeeded: AnswerCaptcha => IO[String]
  ): IO[String] = {
    getCSRFTokenAndPassAntiCrawler.flatMap { csrfToken =>
      useClient { client =>
        import org.http4s.circe.CirceEntityEncoder.*
        client
          .run(
            Method
              .POST(
                uri"https://www.luogu.com.cn/fe/api/problem/submit" / pid,
                commonHeaders(csrfToken).put(Referer(uri"https://www.luogu.com.cn/problem" / pid))
              )
              .withEntity(
                (Map("lang" -> langId.toInt.asJson, "enableO2" -> 1.asJson, "code" -> code.asJson) ++ captcha
                  .map("captcha" -> _.asJson)
                  .toMap).asJson
              )
          )
          .use { response =>
            response.status.code match
              case 200 =>
                response.as[String].flatMap { body =>
                  parse(body).flatMap { json =>
                    JsonPath.root.rid.number
                      .getOption(json)
                      .map(_.toString)
                      .toRight(new Exception("Failed to parse json"))
                  }.liftTo[IO]
                }
              case 403 =>
                response
                  .as[String]
                  .flatMap { body =>
                    parse(body).flatMap { json =>
                      JsonPath.root.errorType.string
                        .getOption(json)
                        .map((json, _))
                        .toRight(new Exception("Failed to parse json"))
                    }.liftTo[IO]
                  }
                  .flatMap { case (json, errorType) =>
                    if (errorType.contains("InvalidCaptchaException")) {
                      JsonPath.root.errorData.interactive.state.string
                        .getOption(json) match {
                        case Some(state) =>
                          captchaNeeded(AnswerCaptcha.YiDun(code, state)).flatMap { captcha =>
                            postAnswer(pid, langId, code, Some(captcha), captchaNeeded)
                          }
                        case None =>
                          client
                            .get[ByteVector](
                              uri"https://www.luogu.com.cn/api/verify/captcha"
                                .withQueryParam("_t", s"${System.currentTimeMillis()}")
                            ) { response =>
                              response.contentType match
                                case Some(contentType) if contentType.mediaType.isImage =>
                                  response.body.compile.to(ByteVector)
                                case _ => IO.raiseError(new Exception("Failed to get captcha"))
                            }
                            .flatMap { captchaImage =>
                              captchaNeeded(AnswerCaptcha.Image(captchaImage)).flatMap { captcha =>
                                postAnswer(pid, langId, code, Some(captcha), captchaNeeded)
                              }
                            }
                      }
                    } else {
                      IO.raiseError(
                        new Exception(
                          s"${JsonPath.root.errorMessage.string.getOption(json).getOrElse("Unknown error")}"
                        )
                      )
                    }
                  }
              case _ =>
                response
                  .as[String]
                  .flatMap { body =>
                    parse(body).flatMap { json =>
                      JsonPath.root.errorMessage.string
                        .getOption(json)
                        .toRight(new Exception("Failed to parse response json"))
                    }.liftTo[IO]
                  }
                  .recoverWith(_ => IO.pure(response.status.code.toString))
                  .flatMap { msg =>
                    IO.raiseError(new Exception(msg))
                  }
          }
      }
    }
  }

  private def getSubmitAnswerResult(oldResponse: LuoGuSubmissionResponse): IO[LuoGuSubmissionResponse] = {
    useClient { client =>
      client
        .expect[String](uri"https://www.luogu.com.cn/record" / oldResponse.submissionId)
        .flatMap { html =>
          Jsoup.parse(html).select("script#lentille-context[type=\"application/json\"]").html() match
            case "" => IO.raiseError(new Exception("Failed to parse submission result"))
            case encoded =>
              parse(encoded).map { json =>
                JsonPath.root.data.record.status.int
                  .getOption(json)
                  .map { status =>
                    val submissionResult = luoguSubmissionStatus(status) match
                      case r @ SubmissionResult.Failure =>
                        val testCaseStatuses =
                          JsonPath.root.data.record.detail.judgeResult.subtasks.each.testCases.each.status.int
                            .getAll(json)
                        val statuses =
                          if testCaseStatuses.nonEmpty then testCaseStatuses
                          else
                            JsonPath.root.data.record.detail.judgeResult.subtasks.each.status.int
                              .getAll(json)
                        statuses
                          .map(luoguSubmissionStatus)
                          .find(it =>
                            it != SubmissionResult.Success && it != SubmissionResult.Processing && it != SubmissionResult.Failure && it != SubmissionResult.Unknown
                          )
                          .getOrElse(r)
                      case r => r
                    val msg = submissionResult match
                      case SubmissionResult.CompilationError =>
                        JsonPath.root.data.record.detail.compileResult.message.string
                          .getOption(json)
                          .getOrElse("")
                      case _ => ""
                    LuoGuSubmissionResponse(oldResponse.submissionId, submissionResult, msg)
                  }
                  .getOrElse(oldResponse)
              }.liftTo[IO]
        }
        .recoverWith {
          case e: UnexpectedStatus if e.status.code == 503 =>
            Temporal[IO].sleep(pollInterval) >> getSubmitAnswerResult(oldResponse)
        }
    }
  }

  override def submitAnswer(
    pid: String,
    langId: String,
    code: String,
    captchaNeeded: AnswerCaptcha => IO[String]
  ): Stream[IO, LuoGuSubmissionResponse] =
    Stream
      .eval(postAnswer(pid, langId, code, None, captchaNeeded))
      .flatMap { submissionId =>
        Stream
          .repeatEval(Temporal[IO].sleep(pollInterval))
          .evalScan(LuoGuSubmissionResponse(submissionId, SubmissionResult.Processing, "")) { (lastResponse, _) =>
            retryingOnErrors(getSubmitAnswerResult(lastResponse))(
              RetryPolicies.limitRetries[IO](5).join(RetryPolicies.exponentialBackoff[IO](pollInterval)),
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

  private def luoguSubmissionStatus(status: Int): SubmissionResult = status match
    case 0  => SubmissionResult.Processing
    case 1  => SubmissionResult.Processing
    case 2  => SubmissionResult.CompilationError
    case 3  => SubmissionResult.OutputLimitExceeded
    case 4  => SubmissionResult.MemoryLimitExceeded
    case 5  => SubmissionResult.Timeout
    case 7  => SubmissionResult.RuntimeError
    case 12 => SubmissionResult.Success
    case _  => SubmissionResult.Failure
}

object LuoGuApi extends LuoGuApi {
  val DefaultPollInterval: FiniteDuration = 2.seconds

  private lazy val defaultInstance: LuoGuApi = apply(HttpClientManager)

  def apply(httpClientManager: HttpClientManager): LuoGuApi =
    apply(httpClientManager, DefaultPollInterval)

  def apply(httpClientManager: HttpClientManager, pollInterval: FiniteDuration): LuoGuApi =
    new HttpLuoGuApi(httpClientManager, pollInterval)

  def apply(client: Client[IO], cookieStore: CookieStore): LuoGuApi =
    apply(client, cookieStore, DefaultPollInterval)

  def apply(client: Client[IO], cookieStore: CookieStore, pollInterval: FiniteDuration): LuoGuApi =
    apply(HttpClientManager.fromClient(client, cookieStore), pollInterval)

  override def checkLogin(): IO[Boolean] =
    defaultInstance.checkLogin()

  override def getUserInfo: IO[LuoGuUserInfo] =
    defaultInstance.getUserInfo

  override def searchChallenges(
    difficulties: Option[LuoGuDifficulty],
    luoguType: Option[LuoGuQuestionBank],
    tags: List[LuoGuTag],
    keyword: Option[String],
    orderBy: Option[(LuoGuSearchOrderBy, OrderDirection)],
    page: Int
  ): IO[(Int, List[LuoGuChallengeItem])] =
    defaultInstance.searchChallenges(difficulties, luoguType, tags, keyword, orderBy, page)

  override def getChallengeData(pid: String): IO[LuoGuChallengeData] =
    defaultInstance.getChallengeData(pid)

  override def submitAnswer(
    pid: String,
    langId: String,
    code: String,
    captchaNeeded: AnswerCaptcha => IO[String]
  ): Stream[IO, LuoGuSubmissionResponse] =
    defaultInstance.submitAnswer(pid, langId, code, captchaNeeded)
}
