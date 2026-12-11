package com.wenjunhuang.codeepiphany.toolwindows.sidebar.submissionlog

import cats.effect.IO
import cats.effect.testing.scalatest.AsyncIOSpec
import com.intellij.ui.scale.JBUIScale
import com.wenjunhuang.codeepiphany.PluginBundle
import com.wenjunhuang.codeepiphany.database.SqliteTestSupport
import com.wenjunhuang.codeepiphany.database.Tables.*
import com.wenjunhuang.codeepiphany.hackerrank.models.HackerRankContest
import com.wenjunhuang.codeepiphany.model.{
  ChallengeDifficulty,
  CodeDojo,
  Language,
  LanguageVersion,
  SubmissionResult
}
import com.wenjunhuang.codeepiphany.model.newtypes.{ ChallengeId, ChallengeLanguageId, SolutionId, SubmissionId }
import com.wenjunhuang.codeepiphany.services.submission.{
  HackerRankSubmissionCaseDetail,
  LeetCodeSubmissionMetrics,
  SubmissionDetail,
  SubmissionHistoryQuery,
  SubmissionPlatformDetail
}
import com.wenjunhuang.codeepiphany.toolwindows.sidebar.submissionlog.SubmissionDetailView.ComponentNames
import com.wenjunhuang.codeepiphany.utils.ColorUtils
import org.scalatest.OptionValues
import org.scalatest.freespec.AsyncFreeSpec
import org.scalatest.matchers.should.Matchers

import java.awt.{ Component, Container }
import java.time.LocalDateTime
import java.util.concurrent.atomic.AtomicReference
import javax.swing.{ JButton, JComponent, JLabel, JPanel, JTextArea, SwingUtilities }
import scala.collection.mutable.ListBuffer

class SubmissionDetailViewSpec extends AsyncFreeSpec with AsyncIOSpec with Matchers with OptionValues {

  JBUIScale.setSystemScaleFactor(1.0f)
  JBUIScale.setUserScaleFactorForTest(1.0f)

  private val sampleTime = LocalDateTime.of(2026, 5, 1, 14, 30, 45)

  private def onEdt[A](body: => A): IO[A] =
    IO.blocking {
      if SwingUtilities.isEventDispatchThread then body
      else
        val result = new AtomicReference[Either[Throwable, A]]()
        SwingUtilities.invokeAndWait { () =>
          result.set(
            try Right(body)
            catch case ex: Throwable => Left(ex)
          )
        }
        result.get() match {
          case Right(value) => value
          case Left(err)    => throw err
        }
    }

  private final class RecordingCodeViewerFactory {
    val calls: ListBuffer[(String, Language)] = ListBuffer.empty

    val factory: SubmissionDetailView.CodeViewerFactory = (code, language) => {
      calls += ((code, language))
      val area = new JTextArea(code)
      area.setName(s"testCodeViewer.${language.value}")
      area
    }
  }

  private def findComponentByName(root: Component, name: String): Option[Component] = {
    if root.getName == name then Some(root)
    else
      root match {
        case container: Container =>
          container.getComponents.iterator.flatMap(findComponentByName(_, name)).nextOption()
        case _ => None
      }
  }

  private def requireLabel(root: JComponent, name: String): JLabel =
    findComponentByName(root, name).value.asInstanceOf[JLabel]

  private def requireButton(root: JComponent, name: String): JButton =
    findComponentByName(root, name).value.asInstanceOf[JButton]

  private def requireTextArea(root: JComponent, name: String): JTextArea =
    findComponentByName(root, name).value.asInstanceOf[JTextArea]

  private def baseDetail(
    dojo: CodeDojo,
    platformDetail: SubmissionPlatformDetail,
    result: SubmissionResult = SubmissionResult.Success,
    language: Language = Language.Java,
    languageVersion: LanguageVersion = LanguageVersion.SpecificVersion("17"),
    submitDateTime: Option[LocalDateTime] = Some(sampleTime),
    submitCode: String = "class Main {}",
    message: String = "",
    detailUrl: Option[String] = Some("https://example.com/submission/1")
  ): SubmissionDetail =
    SubmissionDetail(
      id = SubmissionId(100L),
      dojo = dojo,
      challengeId = ChallengeId(10L),
      challengeTitle = "Sample Problem",
      challengeSlug = "sample-problem",
      challengeDojoId = "1",
      solutionId = SolutionId(20L),
      solutionTitle = Some("Default"),
      challengeLanguageId = ChallengeLanguageId(30L),
      language = language,
      languageVersion = languageVersion,
      dojoSubmissionId = Some("ext-100"),
      submitDateTime = submitDateTime,
      resultDateTime = Some(sampleTime.plusSeconds(5)),
      localCode = submitCode,
      submitCode = submitCode,
      result = result,
      score = None,
      message = message,
      detailUrl = detailUrl,
      platformDetail = platformDetail
    )

  "SubmissionDetailView" - {
    "renders verdict styling, timestamp, message banner, language header, and code viewer uniformly across ACM dojos" in onEdt {
      val codeFactory = new RecordingCodeViewerFactory
      val openedUrls  = ListBuffer.empty[String]
      val view        = new SubmissionDetailView(codeFactory.factory)

      val atCoder = baseDetail(
        dojo = CodeDojo.AtCoder,
        platformDetail = SubmissionPlatformDetail.AtCoder(Some("abc300"), "abc300_a", Some("A")),
        result = SubmissionResult.MemoryLimitExceeded,
        language = Language.Rust,
        languageVersion = LanguageVersion.SpecificVersion("1.70"),
        submitCode = "fn main() { println!(\"ok\"); }",
        message = "MLE on test 4",
        detailUrl = Some("https://atcoder.jp/contests/abc300/submissions/777888")
      )

      view.render(atCoder, onViewInBrowser = Some(url => openedUrls += url))

      val root = view.getComponent
      requireLabel(root, ComponentNames.Verdict).getText shouldBe SubmissionResult.MemoryLimitExceeded.showAsHtml
      requireLabel(root, ComponentNames.Testcases).isVisible shouldBe false
      requireLabel(root, ComponentNames.SubmitDateTime).isVisible shouldBe true
      requireLabel(root, ComponentNames.SubmitDateTime).getText shouldBe
        PluginBundle.message("submissionResult.submitDateTime.text", "2026-05-01 14:30:45")

      val msgPane = findComponentByName(root, ComponentNames.MessagePane).value
      val msgText = requireTextArea(root, ComponentNames.MessageText)
      msgPane.isVisible shouldBe true
      msgPane.getBackground shouldBe ColorUtils.ERROR_BACKGROUND
      msgText.getForeground shouldBe ColorUtils.ERROR_FOREGROUND
      msgText.getText shouldBe "MLE on test 4"
      msgText.isEditable shouldBe false

      findComponentByName(root, ComponentNames.PlatformSlot).value.isVisible shouldBe false
      requireLabel(root, ComponentNames.CodeLabel).getText shouldBe PluginBundle.message("submissionResult.code.text")
      requireLabel(root, ComponentNames.Language).getText shouldBe "Rust1.70"

      codeFactory.calls.toList shouldBe List(("fn main() { println!(\"ok\"); }", Language.Rust))
      requireTextArea(root, "testCodeViewer.rust").getText shouldBe "fn main() { println!(\"ok\"); }"

      val browserButton = requireButton(root, ComponentNames.ViewInBrowser)
      browserButton.isVisible shouldBe true
      browserButton.getText shouldBe PluginBundle.message("submissionResult.viewDetails")
      browserButton.doClick()
      openedUrls.toList shouldBe List("https://atcoder.jp/contests/abc300/submissions/777888")
    }

    "applies success styling for passing messages and hides empty message pane and missing timestamp" in onEdt {
      val codeFactory = new RecordingCodeViewerFactory
      val view        = new SubmissionDetailView(codeFactory.factory)

      val cfSuccess = baseDetail(
        dojo = CodeDojo.CodeForces,
        platformDetail = SubmissionPlatformDetail.CodeForces(Some(1900L), Some("A"), None),
        result = SubmissionResult.Success,
        language = Language.GO,
        languageVersion = LanguageVersion.AnyVersion,
        submitDateTime = None,
        submitCode = "package main\nfunc main() {}",
        message = "Accepted on all pretests"
      )
      view.render(cfSuccess, onViewInBrowser = None)

      val root = view.getComponent
      requireLabel(root, ComponentNames.Verdict).getText shouldBe SubmissionResult.Success.showAsHtml
      requireLabel(root, ComponentNames.SubmitDateTime).isVisible shouldBe false
      requireLabel(root, ComponentNames.Language).getText shouldBe "Go"

      val msgPane = findComponentByName(root, ComponentNames.MessagePane).value
      val msgText = requireTextArea(root, ComponentNames.MessageText)
      msgPane.isVisible shouldBe true
      msgPane.getBackground shouldBe ColorUtils.SUCCESS_BACKGROUND
      msgText.getForeground shouldBe ColorUtils.SUCCESS_FOREGROUND
      msgText.getText shouldBe "Accepted on all pretests"

      val luoGuSilent = baseDetail(
        dojo = CodeDojo.LuoGu,
        platformDetail = SubmissionPlatformDetail.LuoGu,
        result = SubmissionResult.Success,
        language = Language.Kotlin,
        languageVersion = LanguageVersion.AnyVersion,
        message = "   "
      )
      view.render(luoGuSilent, onViewInBrowser = None)
      findComponentByName(root, ComponentNames.MessagePane).value.isVisible shouldBe false
    }

    "gates View in Browser visibility on both detailUrl and callback without accumulating listeners" in onEdt {
      val codeFactory = new RecordingCodeViewerFactory
      val view        = new SubmissionDetailView(codeFactory.factory)
      val root        = view.getComponent
      val button      = requireButton(root, ComponentNames.ViewInBrowser)
      val opened      = ListBuffer.empty[String]

      val withUrl = baseDetail(
        dojo = CodeDojo.LuoGu,
        platformDetail = SubmissionPlatformDetail.LuoGu,
        detailUrl = Some("https://www.luogu.com.cn/record/101")
      )
      val withoutUrl = withUrl.copy(detailUrl = None)
      val blankUrl   = withUrl.copy(detailUrl = Some("   "))

      // Callback absent (e.g. logged out) -> hidden even with URL
      view.render(withUrl, onViewInBrowser = None)
      button.isVisible shouldBe false
      button.doClick()
      opened shouldBe empty

      // URL absent -> hidden even with callback
      view.render(withoutUrl, onViewInBrowser = Some(url => opened += url))
      button.isVisible shouldBe false
      button.doClick()
      opened shouldBe empty

      // Blank URL -> hidden even with callback
      view.render(blankUrl, onViewInBrowser = Some(url => opened += url))
      button.isVisible shouldBe false

      // Both present -> visible, click fires once with exact URL
      view.render(withUrl, onViewInBrowser = Some(url => opened += s"first:$url"))
      button.isVisible shouldBe true
      button.doClick()
      opened.toList shouldBe List("first:https://www.luogu.com.cn/record/101")

      // Re-rendering with a new submission replaces action cleanly without double-firing
      val second = withUrl.copy(detailUrl = Some("https://www.luogu.com.cn/record/202"))
      view.render(second, onViewInBrowser = Some(url => opened += s"second:$url"))
      button.isVisible shouldBe true
      button.doClick()
      opened.toList shouldBe List(
        "first:https://www.luogu.com.cn/record/101",
        "second:https://www.luogu.com.cn/record/202"
      )
    }

    "renders LeetCode success slot with runtime and memory percentiles and omits percentiles when absent" in onEdt {
      val codeFactory = new RecordingCodeViewerFactory
      val view        = new SubmissionDetailView(codeFactory.factory)
      val root        = view.getComponent

      val withPercentiles = baseDetail(
        dojo = CodeDojo.LeetCode,
        platformDetail = SubmissionPlatformDetail.LeetCode(
          Some(
            LeetCodeSubmissionMetrics(
              memory = Some(42100000),
              totalCorrect = Some(63),
              totalTestcases = Some(63),
              statusMemory = Some("42.1 MB"),
              runtimePercentile = Some(98.45f),
              memoryPercentile = Some(76.2f),
              lastTestcase = None,
              inputFormatted = None,
              expectedOutput = None,
              codeOutput = None,
              stdOutput = None,
              statusRuntime = Some("1 ms")
            )
          )
        ),
        result = SubmissionResult.Success,
        message = "Metric | Value\nRuntime | 1 ms"
      )

      view.render(withPercentiles, onViewInBrowser = None)

      requireLabel(root, ComponentNames.Testcases).isVisible shouldBe true
      requireLabel(root, ComponentNames.Testcases).getText shouldBe
        PluginBundle.message("leetcode.submissionResult.testcases.text", 63, 63)
      findComponentByName(root, ComponentNames.MessagePane).value.isVisible shouldBe false
      findComponentByName(root, ComponentNames.PlatformSlot).value.isVisible shouldBe true
      findComponentByName(root, ComponentNames.LeetCodeMetricsSlot) shouldBe defined

      val expectedBeatsRuntime = PluginBundle.message("submissionResult.beats", "98.45")
      val expectedBeatsMemory  = PluginBundle.message("submissionResult.beats", "76.20")
      requireLabel(root, ComponentNames.LeetCodeRuntimeValue).getText shouldBe s"1 ms ($expectedBeatsRuntime)"
      requireLabel(root, ComponentNames.LeetCodeMemoryValue).getText shouldBe s"42.1 MB ($expectedBeatsMemory)"

      val withoutPercentiles = withPercentiles.copy(
        platformDetail = SubmissionPlatformDetail.LeetCode(
          Some(
            LeetCodeSubmissionMetrics(
              memory = None,
              totalCorrect = Some(10),
              totalTestcases = Some(10),
              statusMemory = Some("38.4 MB"),
              runtimePercentile = None,
              memoryPercentile = None,
              lastTestcase = None,
              inputFormatted = None,
              expectedOutput = None,
              codeOutput = None,
              stdOutput = None,
              statusRuntime = Some("12 ms")
            )
          )
        )
      )

      view.render(withoutPercentiles, onViewInBrowser = None)
      requireLabel(root, ComponentNames.LeetCodeRuntimeValue).getText shouldBe "12 ms"
      requireLabel(root, ComponentNames.LeetCodeMemoryValue).getText shouldBe "38.4 MB"
    }

    "renders LeetCode wrong-answer slot with input/output/expected/stdout and falls back to shared message pane on errors or missing metrics" in onEdt {
      val codeFactory = new RecordingCodeViewerFactory
      val view        = new SubmissionDetailView(codeFactory.factory)
      val root        = view.getComponent

      val wrongAnswer = baseDetail(
        dojo = CodeDojo.LeetCodeCN,
        platformDetail = SubmissionPlatformDetail.LeetCode(
          Some(
            LeetCodeSubmissionMetrics(
              memory = None,
              totalCorrect = Some(12),
              totalTestcases = Some(1568),
              statusMemory = None,
              runtimePercentile = None,
              memoryPercentile = None,
              lastTestcase = Some("[2,4,3]\n[5,6,4]"),
              inputFormatted = None,
              expectedOutput = Some("[7,0,8]"),
              codeOutput = Some("[7,0,7]"),
              stdOutput = Some("trace=1"),
              statusRuntime = None
            )
          )
        ),
        result = SubmissionResult.Failure,
        language = Language.Python,
        languageVersion = LanguageVersion.AnyVersion,
        message = "Wrong Answer summary"
      )

      view.render(wrongAnswer, onViewInBrowser = None)

      requireLabel(root, ComponentNames.Testcases).isVisible shouldBe true
      requireLabel(root, ComponentNames.Testcases).getText shouldBe
        PluginBundle.message("leetcode.submissionResult.testcases.text", 12, 1568)
      findComponentByName(root, ComponentNames.MessagePane).value.isVisible shouldBe false
      findComponentByName(root, ComponentNames.LeetCodeWrongAnswerSlot) shouldBe defined
      requireTextArea(root, ComponentNames.LeetCodeInputValue).getText shouldBe "[2,4,3]\n[5,6,4]"
      requireTextArea(root, ComponentNames.LeetCodeOutputValue).getText shouldBe "[7,0,7]"
      requireTextArea(root, ComponentNames.LeetCodeExpectedValue).getText shouldBe "[7,0,8]"
      requireTextArea(root, ComponentNames.LeetCodeStdoutValue).getText shouldBe "trace=1"

      // Compilation error on LeetCode uses the shared error message pane instead of a platform slot
      val compileError = wrongAnswer.copy(
        result = SubmissionResult.CompilationError,
        message = "SyntaxError: invalid syntax"
      )
      view.render(compileError, onViewInBrowser = None)
      findComponentByName(root, ComponentNames.PlatformSlot).value.isVisible shouldBe false
      findComponentByName(root, ComponentNames.MessagePane).value.isVisible shouldBe true
      requireTextArea(root, ComponentNames.MessageText).getText shouldBe "SyntaxError: invalid syntax"
      requireTextArea(root, ComponentNames.MessageText).getForeground shouldBe ColorUtils.ERROR_FOREGROUND

      // Missing metrics row on Success gracefully falls back to message pane
      val missingMetricsSuccess = wrongAnswer.copy(
        result = SubmissionResult.Success,
        message = "Accepted",
        platformDetail = SubmissionPlatformDetail.LeetCode(None)
      )
      view.render(missingMetricsSuccess, onViewInBrowser = None)
      findComponentByName(root, ComponentNames.PlatformSlot).value.isVisible shouldBe false
      findComponentByName(root, ComponentNames.MessagePane).value.isVisible shouldBe true
      requireTextArea(root, ComponentNames.MessageText).getText shouldBe "Accepted"
      requireTextArea(root, ComponentNames.MessageText).getForeground shouldBe ColorUtils.SUCCESS_FOREGROUND
    }

    "renders HackerRank per-case breakdown slot with pass/fail styling and hides slot when no cases exist" in onEdt {
      val codeFactory = new RecordingCodeViewerFactory
      val view        = new SubmissionDetailView(codeFactory.factory)
      val root        = view.getComponent

      val hrCases = List(
        HackerRankSubmissionCaseDetail(1L, 0, Some("Success"), Some("2 3"), Some("5"), Some(0), Some(0.01f), Some(1)),
        HackerRankSubmissionCaseDetail(2L, 1, None, Some("10 20"), Some("30"), Some(0), Some(0.02f), Some(1)),
        HackerRankSubmissionCaseDetail(
          3L,
          2,
          Some("Terminated due to timeout"),
          Some("100000"),
          Some("5000050000"),
          Some(9),
          Some(2.0f),
          Some(0)
        ),
        HackerRankSubmissionCaseDetail(4L, 3, None, None, None, None, None, Some(0))
      )
      val hrTimeout = baseDetail(
        dojo = CodeDojo.HackerRank,
        platformDetail = SubmissionPlatformDetail.HackerRank(None, hrCases),
        result = SubmissionResult.Timeout,
        language = Language.Cpp,
        languageVersion = LanguageVersion.SpecificVersion("20"),
        message = "Terminated due to timeout"
      )

      view.render(hrTimeout, onViewInBrowser = None)

      requireLabel(root, ComponentNames.Testcases).isVisible shouldBe true
      requireLabel(root, ComponentNames.Testcases).getText shouldBe
        PluginBundle.message("hackerrank.submissionResult.testcases.text", 2, 4)
      findComponentByName(root, ComponentNames.MessagePane).value.isVisible shouldBe true
      requireTextArea(root, ComponentNames.MessageText).getText shouldBe "Terminated due to timeout"
      findComponentByName(root, ComponentNames.PlatformSlot).value.isVisible shouldBe true
      findComponentByName(root, ComponentNames.HackerRankCasesSlot) shouldBe defined

      requireLabel(root, s"${ComponentNames.HackerRankCasePrefix}0.label").getText shouldBe
        PluginBundle.message("hackerrank.submissionResult.testcase.title", 0)
      val case0Status = requireLabel(root, s"${ComponentNames.HackerRankCasePrefix}0.status")
      case0Status.getText shouldBe "Success"
      case0Status.getForeground shouldBe ColorUtils.SUCCESS_FOREGROUND
      requireLabel(root, s"${ComponentNames.HackerRankCasePrefix}0.time").getText shouldBe "0.01 s"

      val case1Status = requireLabel(root, s"${ComponentNames.HackerRankCasePrefix}1.status")
      case1Status.getText shouldBe PluginBundle.message("hackerrank.submissionResult.testcase.passed")
      case1Status.getForeground shouldBe ColorUtils.SUCCESS_FOREGROUND

      val case2Status = requireLabel(root, s"${ComponentNames.HackerRankCasePrefix}2.status")
      case2Status.getText shouldBe "Terminated due to timeout"
      case2Status.getForeground shouldBe ColorUtils.ERROR_FOREGROUND
      requireLabel(root, s"${ComponentNames.HackerRankCasePrefix}2.time").getText shouldBe "2.00 s"

      val case3Status = requireLabel(root, s"${ComponentNames.HackerRankCasePrefix}3.status")
      case3Status.getText shouldBe PluginBundle.message("hackerrank.submissionResult.testcase.failed")
      case3Status.getForeground shouldBe ColorUtils.ERROR_FOREGROUND
      findComponentByName(root, s"${ComponentNames.HackerRankCasePrefix}3.time") shouldBe None

      // HackerRank with empty cases (e.g. compilation error) hides both badge and case slot
      val hrCompileError = hrTimeout.copy(
        result = SubmissionResult.CompilationError,
        message = "main.cpp:1:1: error",
        platformDetail = SubmissionPlatformDetail.HackerRank(None, Nil)
      )
      view.render(hrCompileError, onViewInBrowser = None)
      requireLabel(root, ComponentNames.Testcases).isVisible shouldBe false
      findComponentByName(root, ComponentNames.PlatformSlot).value.isVisible shouldBe false
      findComponentByName(root, ComponentNames.MessagePane).value.isVisible shouldBe true
      requireTextArea(root, ComponentNames.MessageText).getText shouldBe "main.cpp:1:1: error"
    }

    "switches cleanly between empty state and rendered details in SubmissionView using resolveBrowserOpener" in onEdt {
      val codeFactory = new RecordingCodeViewerFactory
      var loggedInSet = Set[CodeDojo](CodeDojo.AtCoder)
      val opened      = ListBuffer.empty[(CodeDojo, String)]

      val submissionView = new SubmissionView(
        submissionLogComponent = new JPanel(),
        resolveBrowserOpener = detail =>
          Option.when(loggedInSet.contains(detail.dojo)) { url =>
            opened += ((detail.dojo, url))
          },
        codeViewerFactory = codeFactory.factory
      )

      // Initially shows empty state (no verdict label in component tree)
      findComponentByName(submissionView, ComponentNames.Verdict) shouldBe None

      val atCoder = baseDetail(
        dojo = CodeDojo.AtCoder,
        platformDetail = SubmissionPlatformDetail.AtCoder(Some("abc300"), "abc300_a", Some("A")),
        detailUrl = Some("https://atcoder.jp/contests/abc300/submissions/123")
      )
      submissionView.setDetail(atCoder)
      val btn = requireButton(submissionView, ComponentNames.ViewInBrowser)
      btn.isVisible shouldBe true
      btn.doClick()
      opened.toList shouldBe List((CodeDojo.AtCoder, "https://atcoder.jp/contests/abc300/submissions/123"))

      // Dynamic login state change is reflected on subsequent selection
      loggedInSet = Set.empty
      submissionView.setDetail(atCoder)
      requireButton(submissionView, ComponentNames.ViewInBrowser).isVisible shouldBe false

      // Returning to empty state hides detail view
      submissionView.setDetailEmpty()
      findComponentByName(submissionView, ComponentNames.Verdict) shouldBe None
    }

    "renders all SubmissionResult verdicts and integrates end-to-end with SubmissionHistoryQuery across all six dojos" in {
      SqliteTestSupport.withMigratedDatabase { dsl =>
        val detailsIO = IO {
          def seed(
            cid: Long,
            clid: Long,
            sid: Long,
            subId: Long,
            dojo: CodeDojo,
            dojoId: String,
            slug: String,
            lang: Language,
            res: SubmissionResult,
            extId: String,
            code: String,
            msg: String
          ): SubmissionId = {
            dsl
              .newRecord(CHALLENGE)
              .setId(cid)
              .setTitle(slug)
              .setSlug(slug)
              .setDojo(dojo.value)
              .setDojoid(dojoId)
              .setDifficulty(ChallengeDifficulty.Easy.value)
              .setDescription("")
              .store()
            dsl
              .newRecord(CHALLENGE_LANGUAGE)
              .setId(clid)
              .setChallengeid(cid)
              .setLanguage(lang.value)
              .setLanguageversion("")
              .setCodetemplate("")
              .store()
            dsl
              .newRecord(SOLUTION)
              .setId(sid)
              .setChallengeid(cid)
              .setCreatedatetime(sampleTime)
              .setTitle("Default")
              .setIsdefault(1)
              .store()
            dsl
              .newRecord(SOLUTION_SUBMISSION)
              .setId(subId)
              .setDojosubmissionid(extId)
              .setSubmitdatetime(sampleTime)
              .setLocalcode(code)
              .setSubmitcode(code)
              .setResult(res.value)
              .setSolutionid(sid)
              .setChallengelanguageid(clid)
              .setMessage(msg)
              .store()
            SubmissionId(subId)
          }

          val lcId = seed(
            1,
            11,
            101,
            1001,
            CodeDojo.LeetCode,
            "1",
            "two-sum",
            Language.Java,
            SubmissionResult.Success,
            "lc-1",
            "lc code",
            "ok"
          )
          dsl
            .newRecord(LEETCODE_SUBMISSION)
            .setId(lcId.value)
            .setTotalcorrect(Int.box(50))
            .setTotaltestcases(Int.box(50))
            .setStatusruntime("2 ms")
            .setStatusmemory("41.0 MB")
            .setRuntimepercentile(Float.box(95.0f))
            .setMemorypercentile(Float.box(80.0f))
            .store()

          val lccnId = seed(
            2,
            12,
            102,
            1002,
            CodeDojo.LeetCodeCN,
            "2",
            "add-two",
            Language.Python,
            SubmissionResult.Failure,
            "lccn-2",
            "lccn code",
            "wa"
          )
          dsl
            .newRecord(LEETCODE_SUBMISSION)
            .setId(lccnId.value)
            .setTotalcorrect(Int.box(3))
            .setTotaltestcases(Int.box(10))
            .setInputformatted("[1,2]")
            .setCodeoutput("2")
            .setExpectedoutput("3")
            .store()

          val hrId = seed(
            3,
            13,
            103,
            1003,
            CodeDojo.HackerRank,
            "hr-3",
            "solve",
            Language.Cpp,
            SubmissionResult.Success,
            "hr-3",
            "hr code",
            "Accepted"
          )
          dsl
            .newRecord(HACKERRANK_CHALLENGE)
            .setId(3L)
            .setContest(HackerRankContest.Master.slug)
            .setContestslug(HackerRankContest.Master.slug)
            .store()
          dsl
            .newRecord(HACKERRANK_SUBMISSION_CASE)
            .setId(3001L)
            .setSubmissionid(hrId.value)
            .setNum(Int.box(0))
            .setTestcasemessage("Success")
            .setCodecheckertime(Float.box(0.05f))
            .setTestcasestatus(Int.box(1))
            .store()

          val cfId = seed(
            4,
            14,
            104,
            1004,
            CodeDojo.CodeForces,
            "1900A",
            "cover",
            Language.GO,
            SubmissionResult.RuntimeError,
            "cf-4",
            "cf code",
            "RE"
          )
          dsl.newRecord(CODEFORCES_CHALLENGE).setId(4L).setContestid(Long.box(1900L)).setIndex("A").store()

          val acId = seed(
            5,
            15,
            105,
            1005,
            CodeDojo.AtCoder,
            "abc300_a",
            "abc",
            Language.Rust,
            SubmissionResult.OutputLimitExceeded,
            "ac-5",
            "ac code",
            "OLE"
          )
          dsl
            .newRecord(ATCODER_CHALLENGE)
            .setId(5L)
            .setContestid("abc300")
            .setProblemindex("A")
            .setTitle("abc")
            .store()

          val lgId = seed(
            6,
            16,
            106,
            1006,
            CodeDojo.LuoGu,
            "P1001",
            "p1001",
            Language.Kotlin,
            SubmissionResult.InternalError,
            "lg-6",
            "lg code",
            "IE"
          )

          List(lcId, lccnId, hrId, cfId, acId, lgId).map { id =>
            SubmissionHistoryQuery.findSubmissionDetail(dsl, id).value
          }
        }

        detailsIO.flatMap { details =>
          onEdt {
            val codeFactory = new RecordingCodeViewerFactory
            val view        = new SubmissionDetailView(codeFactory.factory)
            val root        = view.getComponent
            val openedUrls  = ListBuffer.empty[String]

            details.foreach { detail =>
              view.render(detail, onViewInBrowser = Some(url => openedUrls += url))
              requireLabel(root, ComponentNames.Verdict).getText shouldBe detail.result.showAsHtml
              val slotVisible = findComponentByName(root, ComponentNames.PlatformSlot).value.isVisible
              detail.dojo match {
                case CodeDojo.LeetCode =>
                  slotVisible shouldBe true
                  findComponentByName(root, ComponentNames.LeetCodeMetricsSlot) shouldBe defined
                case CodeDojo.LeetCodeCN =>
                  slotVisible shouldBe true
                  findComponentByName(root, ComponentNames.LeetCodeWrongAnswerSlot) shouldBe defined
                case CodeDojo.HackerRank =>
                  slotVisible shouldBe true
                  findComponentByName(root, ComponentNames.HackerRankCasesSlot) shouldBe defined
                case CodeDojo.CodeForces | CodeDojo.AtCoder | CodeDojo.LuoGu =>
                  slotVisible shouldBe false
              }
              val btn = requireButton(root, ComponentNames.ViewInBrowser)
              btn.isVisible shouldBe true
              btn.doClick()
            }

            openedUrls.toList shouldBe List(
              "https://leetcode.com/problems/two-sum/submissions/lc-1/",
              "https://leetcode.cn/problems/add-two/submissions/lccn-2/",
              "https://hackerrank.com/challenges/solve/submissions/code/hr-3",
              "https://codeforces.com/problemset/submission/1900/cf-4",
              "https://atcoder.jp/contests/abc300/submissions/ac-5/",
              "https://luogu.com.cn/record/lg-6"
            )

            // Verify companion apply factory and Scrollable width tracking
            val oneShot = SubmissionDetailView(details.head, None, codeFactory.factory)
            oneShot.getScrollableTracksViewportWidth shouldBe true
            oneShot.currentModel.value.verdictHtml shouldBe SubmissionResult.Success.showAsHtml

            // Verify SubmissionResult coverage for all 10 enum values
            SubmissionResult.values.foreach { verdict =>
              val model = SubmissionDetailModel.from(
                baseDetail(CodeDojo.LuoGu, SubmissionPlatformDetail.LuoGu, result = verdict),
                canOpenInBrowser = false
              )
              model.verdictHtml shouldBe verdict.showAsHtml
            }

            succeed
          }
        }
      }
    }
  }
}
