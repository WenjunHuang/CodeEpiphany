package com.wenjunhuang.codeepiphany.toolwindows.sidebar.submissionlog

import cats.syntax.all.*
import com.intellij.codeInsight.hint.EditorFragmentComponent
import com.intellij.ide.ui.laf.darcula.ui.DarculaEditorTextFieldBorder
import com.intellij.openapi.editor.EditorFactory
import com.intellij.openapi.editor.colors.EditorFontType
import com.intellij.openapi.fileTypes.FileTypeManager
import com.intellij.openapi.util.text.StringUtil
import com.intellij.ui.EditorTextField
import com.intellij.ui.components.JBTextArea
import com.intellij.util.ui.{ JBFont, JBUI }
import com.wenjunhuang.codeepiphany.PluginBundle
import com.wenjunhuang.codeepiphany.model.{ Language, SubmissionResult }
import com.wenjunhuang.codeepiphany.model.template.ChallengeFileTemplateHighlighter
import com.wenjunhuang.codeepiphany.services.submission.{
  HackerRankSubmissionCaseDetail,
  LeetCodeSubmissionMetrics,
  SubmissionDetail,
  SubmissionPlatformDetail
}
import com.wenjunhuang.codeepiphany.toolwindows.sidebar.submissionlog.SubmissionDetailView.*
import com.wenjunhuang.codeepiphany.utils.ColorUtils
import com.wenjunhuang.codeepiphany.utils.ui.{ BackgroundRoundedPanel, TagUI }

import java.awt.{ BorderLayout, Dimension, GridBagConstraints, GridBagLayout, Rectangle }
import java.time.format.DateTimeFormatter
import java.util.Locale
import javax.swing.{ JButton, JComponent, JLabel, JPanel, JViewport, Scrollable }

final case class LeetCodeSuccessMetricsView(
  runtimeLabel: String,
  runtimeValue: String,
  memoryLabel: String,
  memoryValue: String
)

final case class LeetCodeWrongAnswerView(
  inputLabel: String,
  inputValue: String,
  outputLabel: String,
  outputValue: String,
  expectedLabel: String,
  expectedValue: String,
  stdoutSection: Option[(String, String)]
)

final case class HackerRankCaseRowView(
  caseLabel: String,
  statusText: String,
  isPassed: Boolean,
  timeText: Option[String]
)

enum SubmissionDetailPlatformSlot {
  case NoneSlot
  case LeetCodeMetrics(metrics: LeetCodeSuccessMetricsView)
  case LeetCodeWrongAnswer(wrongAnswer: LeetCodeWrongAnswerView)
  case HackerRankCases(cases: List[HackerRankCaseRowView])
}

enum SubmissionMessageTone {
  case Success
  case Error
}

final case class SubmissionMessageView(
  text: String,
  tone: SubmissionMessageTone
)

final case class SubmissionDetailModel(
  verdictHtml: String,
  testcaseSummary: Option[String],
  submitDateTimeText: Option[String],
  browserUrl: Option[String],
  viewDetailsButtonText: String,
  message: Option[SubmissionMessageView],
  platformSlot: SubmissionDetailPlatformSlot,
  codeSectionLabel: String,
  languageLabel: String,
  submitCode: String,
  language: Language
)

object SubmissionDetailModel {
  private val SubmitDateTimeFormatter: DateTimeFormatter =
    DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")

  def from(detail: SubmissionDetail, canOpenInBrowser: Boolean): SubmissionDetailModel = {
    val testcaseSummary = detail.platformDetail match {
      case SubmissionPlatformDetail.LeetCode(Some(metrics)) =>
        (metrics.totalCorrect, metrics.totalTestcases).mapN { (passed, total) =>
          PluginBundle.message("leetcode.submissionResult.testcases.text", passed, total)
        }
      case hr: SubmissionPlatformDetail.HackerRank if hr.cases.nonEmpty =>
        Some(PluginBundle.message("hackerrank.submissionResult.testcases.text", hr.passedCaseCount, hr.totalCaseCount))
      case _ =>
        None
    }

    val submitDateTimeText = detail.submitDateTime.map { dt =>
      PluginBundle.message("submissionResult.submitDateTime.text", dt.format(SubmitDateTimeFormatter))
    }

    val browserUrl =
      Option.when(canOpenInBrowser)(detail.detailUrl.map(_.trim).filter(_.nonEmpty)).flatten

    val (platformSlot, message) = buildPlatformSlotAndMessage(detail)

    SubmissionDetailModel(
      verdictHtml = detail.result.showAsHtml,
      testcaseSummary = testcaseSummary,
      submitDateTimeText = submitDateTimeText,
      browserUrl = browserUrl,
      viewDetailsButtonText = PluginBundle.message("submissionResult.viewDetails"),
      message = message,
      platformSlot = platformSlot,
      codeSectionLabel = PluginBundle.message("submissionResult.code.text"),
      languageLabel = Language.prettyPrint(detail.language, detail.languageVersion).trim,
      submitCode = detail.submitCode,
      language = detail.language
    )
  }

  private def buildPlatformSlotAndMessage(
    detail: SubmissionDetail
  ): (SubmissionDetailPlatformSlot, Option[SubmissionMessageView]) =
    detail.platformDetail match {
      case SubmissionPlatformDetail.LeetCode(metricsOpt) =>
        detail.result match {
          case SubmissionResult.Success =>
            metricsOpt.flatMap(buildLeetCodeMetricsView) match {
              case Some(metricsView) =>
                (SubmissionDetailPlatformSlot.LeetCodeMetrics(metricsView), None)
              case None =>
                (
                  SubmissionDetailPlatformSlot.NoneSlot,
                  nonBlankMessage(detail.message, SubmissionMessageTone.Success)
                )
            }
          case SubmissionResult.Failure =>
            metricsOpt.flatMap(buildLeetCodeWrongAnswerView) match {
              case Some(waView) =>
                (SubmissionDetailPlatformSlot.LeetCodeWrongAnswer(waView), None)
              case None =>
                (
                  SubmissionDetailPlatformSlot.NoneSlot,
                  nonBlankMessage(detail.message, SubmissionMessageTone.Error)
                )
            }
          case _ =>
            (
              SubmissionDetailPlatformSlot.NoneSlot,
              nonBlankMessage(detail.message, SubmissionMessageTone.Error)
            )
        }

      case SubmissionPlatformDetail.HackerRank(_, cases) =>
        val slot =
          if cases.nonEmpty then SubmissionDetailPlatformSlot.HackerRankCases(cases.map(buildHackerRankCaseRow))
          else SubmissionDetailPlatformSlot.NoneSlot
        (slot, nonBlankMessage(detail.message, toneFor(detail.result)))

      case SubmissionPlatformDetail.CodeForces(_, _, _) | SubmissionPlatformDetail.AtCoder(_, _, _) |
          SubmissionPlatformDetail.LuoGu =>
        (SubmissionDetailPlatformSlot.NoneSlot, nonBlankMessage(detail.message, toneFor(detail.result)))
    }

  private def toneFor(result: SubmissionResult): SubmissionMessageTone =
    result match {
      case SubmissionResult.Success => SubmissionMessageTone.Success
      case _                        => SubmissionMessageTone.Error
    }

  private def nonBlankMessage(message: String, tone: SubmissionMessageTone): Option[SubmissionMessageView] =
    Option(message).filter(_.trim.nonEmpty).map(SubmissionMessageView(_, tone))

  private def buildLeetCodeMetricsView(metrics: LeetCodeSubmissionMetrics): Option[LeetCodeSuccessMetricsView] = {
    val runtimeVal = metrics.statusRuntime.map(_.trim).filter(_.nonEmpty)
    val memoryVal  = metrics.statusMemory.map(_.trim).filter(_.nonEmpty)
    val hasAny =
      runtimeVal.isDefined || memoryVal.isDefined ||
        metrics.runtimePercentile.isDefined || metrics.memoryPercentile.isDefined

    Option.when(hasAny) {
      LeetCodeSuccessMetricsView(
        runtimeLabel = PluginBundle.message("leetcode.submissionResult.runtime.text"),
        runtimeValue = formatMetricWithPercentile(runtimeVal, metrics.runtimePercentile),
        memoryLabel = PluginBundle.message("leetcode.submissionResult.memory.text"),
        memoryValue = formatMetricWithPercentile(memoryVal, metrics.memoryPercentile)
      )
    }
  }

  private def formatMetricWithPercentile(value: Option[String], percentile: Option[Float]): String = {
    val beatsText = percentile.map(p => PluginBundle.message("submissionResult.beats", formatDecimal(p)))
    (value, beatsText) match {
      case (Some(v), Some(b)) => s"$v ($b)"
      case (Some(v), None)    => v
      case (None, Some(b))    => b
      case (None, None)       => "-"
    }
  }

  private def buildLeetCodeWrongAnswerView(metrics: LeetCodeSubmissionMetrics): Option[LeetCodeWrongAnswerView] = {
    val input    = metrics.inputFormatted.filter(_.nonEmpty).orElse(metrics.lastTestcase.filter(_.nonEmpty))
    val output   = metrics.codeOutput.filter(_.nonEmpty)
    val expected = metrics.expectedOutput.filter(_.nonEmpty)
    val stdout   = metrics.stdOutput.filter(_.nonEmpty)
    val hasAny   = input.isDefined || output.isDefined || expected.isDefined || stdout.isDefined

    Option.when(hasAny) {
      LeetCodeWrongAnswerView(
        inputLabel = PluginBundle.message("leetcode.submissionResult.wrongAnswer.input.text"),
        inputValue = input.getOrElse(""),
        outputLabel = PluginBundle.message("leetcode.submissionResult.wrongAnswer.output.text"),
        outputValue = output.getOrElse(""),
        expectedLabel = PluginBundle.message("leetcode.submissionResult.wrongAnswer.expected.text"),
        expectedValue = expected.getOrElse(""),
        stdoutSection = stdout.map(out => (PluginBundle.message("leetcode.submissionResult.wrongAnswer.stdout.text"), out))
      )
    }
  }

  private def buildHackerRankCaseRow(c: HackerRankSubmissionCaseDetail): HackerRankCaseRowView = {
    val statusText = c.testcaseMessage
      .map(_.trim)
      .filter(_.nonEmpty)
      .getOrElse(
        if c.isPassed then PluginBundle.message("hackerrank.submissionResult.testcase.passed")
        else PluginBundle.message("hackerrank.submissionResult.testcase.failed")
      )
    HackerRankCaseRowView(
      caseLabel = PluginBundle.message("hackerrank.submissionResult.testcase.title", c.num),
      statusText = statusText,
      isPassed = c.isPassed,
      timeText = c.codecheckerTime.map(t => s"${formatDecimal(t)} s")
    )
  }

  private def formatDecimal(value: Float): String =
    String.format(Locale.ROOT, "%.2f", Float.box(value))
}

/** Unified submission detail panel rendering verdict header, timestamp, message banner,
  * optional platform-specific slots (LeetCode runtime/memory metrics or wrong-answer breakdown,
  * HackerRank per-case results), and a syntax-highlighted code viewer across all six dojos.
  */
class SubmissionDetailView(
  codeViewerFactory: CodeViewerFactory = createIntelliJCodeViewer
) extends JPanel(new GridBagLayout())
    with Scrollable {

  private var myCurrentModel: Option[SubmissionDetailModel] = None
  private var myCurrentBrowserAction: Option[() => Unit]    = None

  private val myVerdictLabel = new JLabel()
  myVerdictLabel.setName(ComponentNames.Verdict)
  myVerdictLabel.setFont(JBFont.create(myVerdictLabel.getFont).biggerOn(1.5f))

  private val myTestcasesLabel = new JLabel()
  myTestcasesLabel.setName(ComponentNames.Testcases)
  myTestcasesLabel.setVisible(false)

  private val myViewInBrowserButton = new JButton(PluginBundle.message("submissionResult.viewDetails"))
  myViewInBrowserButton.setName(ComponentNames.ViewInBrowser)
  myViewInBrowserButton.setVisible(false)
  myViewInBrowserButton.addActionListener(_ => myCurrentBrowserAction.foreach(_.apply()))

  private val mySubmitDateTimeLabel = new JLabel()
  mySubmitDateTimeLabel.setName(ComponentNames.SubmitDateTime)
  mySubmitDateTimeLabel.setVisible(false)

  private val myMessageTextArea = createReadOnlyTextArea("")
  myMessageTextArea.setName(ComponentNames.MessageText)

  private val myMessagePane = new BackgroundRoundedPanel(12, new BorderLayout())
  myMessagePane.setName(ComponentNames.MessagePane)
  myMessagePane.setBorder(JBUI.Borders.empty(6, 8))
  myMessagePane.add(myMessageTextArea, BorderLayout.CENTER)
  myMessagePane.setVisible(false)

  private val myPlatformSlotPanel = new JPanel(new BorderLayout())
  myPlatformSlotPanel.setName(ComponentNames.PlatformSlot)
  myPlatformSlotPanel.setOpaque(false)
  myPlatformSlotPanel.setVisible(false)

  private val myCodeLabel = new JLabel(PluginBundle.message("submissionResult.code.text"))
  myCodeLabel.setName(ComponentNames.CodeLabel)
  myCodeLabel.setBorder(JBUI.Borders.emptyRight(4))

  private val myLanguageLabel = new JLabel()
  myLanguageLabel.setName(ComponentNames.Language)
  myLanguageLabel.setBorder(
    JBUI.Borders.compound(
      JBUI.Borders.customLine(JBUI.CurrentTheme.CustomFrameDecorations.separatorForeground(), 0, 1, 0, 0),
      JBUI.Borders.emptyLeft(4)
    )
  )

  private val myCodeViewerContainer = new JPanel(new BorderLayout())
  myCodeViewerContainer.setName(ComponentNames.CodeViewerContainer)
  myCodeViewerContainer.setOpaque(false)

  initLayout()

  def getComponent: JComponent = this

  def currentModel: Option[SubmissionDetailModel] = myCurrentModel

  override def getPreferredScrollableViewportSize: Dimension = getPreferredSize

  override def getScrollableUnitIncrement(visibleRect: Rectangle, orientation: Int, direction: Int): Int =
    JBUI.scale(16)

  override def getScrollableBlockIncrement(visibleRect: Rectangle, orientation: Int, direction: Int): Int =
    math.max(visibleRect.height, JBUI.scale(16))

  override def getScrollableTracksViewportWidth: Boolean = true

  override def getScrollableTracksViewportHeight: Boolean =
    getParent match {
      case vp: JViewport => getPreferredSize.height < vp.getHeight
      case _             => false
    }

  def render(detail: SubmissionDetail, onViewInBrowser: Option[String => Unit] = None): Unit = {
    val model = SubmissionDetailModel.from(detail, canOpenInBrowser = onViewInBrowser.isDefined)
    myCurrentModel = Some(model)

    myVerdictLabel.setText(model.verdictHtml)

    model.testcaseSummary match {
      case Some(summary) =>
        myTestcasesLabel.setText(summary)
        myTestcasesLabel.setVisible(true)
      case None =>
        myTestcasesLabel.setText("")
        myTestcasesLabel.setVisible(false)
    }

    (model.browserUrl, onViewInBrowser) match {
      case (Some(url), Some(callback)) =>
        myCurrentBrowserAction = Some(() => callback(url))
        myViewInBrowserButton.setText(model.viewDetailsButtonText)
        myViewInBrowserButton.setVisible(true)
      case _ =>
        myCurrentBrowserAction = None
        myViewInBrowserButton.setVisible(false)
    }

    model.submitDateTimeText match {
      case Some(text) =>
        mySubmitDateTimeLabel.setText(text)
        mySubmitDateTimeLabel.setVisible(true)
      case None =>
        mySubmitDateTimeLabel.setText("")
        mySubmitDateTimeLabel.setVisible(false)
    }

    model.message match {
      case Some(msg) =>
        myMessageTextArea.setText(msg.text)
        msg.tone match {
          case SubmissionMessageTone.Success =>
            myMessagePane.setBackground(ColorUtils.SUCCESS_BACKGROUND)
            myMessageTextArea.setForeground(ColorUtils.SUCCESS_FOREGROUND)
          case SubmissionMessageTone.Error =>
            myMessagePane.setBackground(ColorUtils.ERROR_BACKGROUND)
            myMessageTextArea.setForeground(ColorUtils.ERROR_FOREGROUND)
        }
        myMessagePane.setVisible(true)
      case None =>
        myMessageTextArea.setText("")
        myMessagePane.setVisible(false)
    }

    updatePlatformSlot(model.platformSlot)

    myCodeLabel.setText(model.codeSectionLabel)
    myLanguageLabel.setText(model.languageLabel)

    myCodeViewerContainer.removeAll()
    myCodeViewerContainer.add(codeViewerFactory(model.submitCode, model.language), BorderLayout.CENTER)

    revalidate()
    repaint()
  }

  private def initLayout(): Unit = {
    setBorder(JBUI.Borders.empty(4, 6))

    val headerPanel = new JPanel(new GridBagLayout())
    headerPanel.setOpaque(false)
    headerPanel.add(
      myVerdictLabel,
      gbc(gridx = 0, gridy = 0, anchor = GridBagConstraints.WEST, insets = JBUI.insetsRight(6))
    )
    headerPanel.add(
      myTestcasesLabel,
      gbc(gridx = 1, gridy = 0, anchor = GridBagConstraints.WEST, insets = JBUI.insetsRight(6))
    )
    headerPanel.add(
      myViewInBrowserButton,
      gbc(gridx = 2, gridy = 0, anchor = GridBagConstraints.WEST)
    )
    headerPanel.add(
      horizontalGlue(),
      gbc(gridx = 3, gridy = 0, weightx = 1.0, fill = GridBagConstraints.HORIZONTAL)
    )

    val codeHeaderPanel = new JPanel(new GridBagLayout())
    codeHeaderPanel.setOpaque(false)
    codeHeaderPanel.add(
      myCodeLabel,
      gbc(gridx = 0, gridy = 0, anchor = GridBagConstraints.WEST)
    )
    codeHeaderPanel.add(
      myLanguageLabel,
      gbc(gridx = 1, gridy = 0, anchor = GridBagConstraints.WEST)
    )
    codeHeaderPanel.add(
      horizontalGlue(),
      gbc(gridx = 2, gridy = 0, weightx = 1.0, fill = GridBagConstraints.HORIZONTAL)
    )

    add(
      headerPanel,
      gbc(gridx = 0, gridy = 0, weightx = 1.0, fill = GridBagConstraints.HORIZONTAL, insets = JBUI.insetsBottom(5))
    )
    add(
      mySubmitDateTimeLabel,
      gbc(
        gridx = 0,
        gridy = 1,
        weightx = 1.0,
        anchor = GridBagConstraints.WEST,
        fill = GridBagConstraints.HORIZONTAL,
        insets = JBUI.insetsBottom(5)
      )
    )
    add(
      myMessagePane,
      gbc(gridx = 0, gridy = 2, weightx = 1.0, fill = GridBagConstraints.HORIZONTAL, insets = JBUI.insetsBottom(5))
    )
    add(
      myPlatformSlotPanel,
      gbc(gridx = 0, gridy = 3, weightx = 1.0, fill = GridBagConstraints.HORIZONTAL, insets = JBUI.insetsBottom(5))
    )
    add(
      codeHeaderPanel,
      gbc(gridx = 0, gridy = 4, weightx = 1.0, fill = GridBagConstraints.HORIZONTAL, insets = JBUI.insetsBottom(4))
    )
    add(
      myCodeViewerContainer,
      gbc(gridx = 0, gridy = 5, weightx = 1.0, weighty = 1.0, fill = GridBagConstraints.BOTH)
    )
  }

  private def updatePlatformSlot(slot: SubmissionDetailPlatformSlot): Unit = {
    myPlatformSlotPanel.removeAll()
    slot match {
      case SubmissionDetailPlatformSlot.NoneSlot =>
        myPlatformSlotPanel.setVisible(false)

      case SubmissionDetailPlatformSlot.LeetCodeMetrics(metrics) =>
        myPlatformSlotPanel.add(buildLeetCodeMetricsPanel(metrics), BorderLayout.CENTER)
        myPlatformSlotPanel.setVisible(true)

      case SubmissionDetailPlatformSlot.LeetCodeWrongAnswer(wa) =>
        myPlatformSlotPanel.add(buildLeetCodeWrongAnswerPanel(wa), BorderLayout.CENTER)
        myPlatformSlotPanel.setVisible(true)

      case SubmissionDetailPlatformSlot.HackerRankCases(cases) =>
        myPlatformSlotPanel.add(buildHackerRankCasesPanel(cases), BorderLayout.CENTER)
        myPlatformSlotPanel.setVisible(true)
    }
  }

  private def buildLeetCodeMetricsPanel(metrics: LeetCodeSuccessMetricsView): JComponent = {
    val panel = new JPanel(new GridBagLayout())
    panel.setName(ComponentNames.LeetCodeMetricsSlot)
    panel.setOpaque(false)

    val runtimeTitle = new JLabel(metrics.runtimeLabel)
    val runtimeValue = new JLabel(metrics.runtimeValue)
    runtimeValue.setName(ComponentNames.LeetCodeRuntimeValue)

    val memoryTitle = new JLabel(metrics.memoryLabel)
    val memoryValue = new JLabel(metrics.memoryValue)
    memoryValue.setName(ComponentNames.LeetCodeMemoryValue)

    panel.add(
      runtimeTitle,
      gbc(gridx = 0, gridy = 0, anchor = GridBagConstraints.WEST, insets = JBUI.insets(0, 0, 4, 8))
    )
    panel.add(
      runtimeValue,
      gbc(gridx = 1, gridy = 0, anchor = GridBagConstraints.WEST, insets = JBUI.insetsBottom(4))
    )
    panel.add(
      horizontalGlue(),
      gbc(gridx = 2, gridy = 0, weightx = 1.0, fill = GridBagConstraints.HORIZONTAL)
    )
    panel.add(
      memoryTitle,
      gbc(gridx = 0, gridy = 1, anchor = GridBagConstraints.WEST, insets = JBUI.insetsRight(8))
    )
    panel.add(
      memoryValue,
      gbc(gridx = 1, gridy = 1, anchor = GridBagConstraints.WEST)
    )
    panel.add(
      horizontalGlue(),
      gbc(gridx = 2, gridy = 1, weightx = 1.0, fill = GridBagConstraints.HORIZONTAL)
    )
    panel
  }

  private def buildLeetCodeWrongAnswerPanel(wa: LeetCodeWrongAnswerView): JComponent = {
    val panel = new JPanel(new GridBagLayout())
    panel.setName(ComponentNames.LeetCodeWrongAnswerSlot)
    panel.setOpaque(false)

    val sections = List(
      (wa.inputLabel, wa.inputValue, ComponentNames.LeetCodeInputValue),
      (wa.outputLabel, wa.outputValue, ComponentNames.LeetCodeOutputValue),
      (wa.expectedLabel, wa.expectedValue, ComponentNames.LeetCodeExpectedValue)
    ) ++ wa.stdoutSection.map { case (label, value) => (label, value, ComponentNames.LeetCodeStdoutValue) }

    sections.zipWithIndex.foreach { case ((title, value, valueName), idx) =>
      val rowBase = idx * 2
      val label   = new JLabel(title)
      panel.add(
        label,
        gbc(
          gridx = 0,
          gridy = rowBase,
          weightx = 1.0,
          anchor = GridBagConstraints.WEST,
          fill = GridBagConstraints.HORIZONTAL,
          insets = JBUI.insetsBottom(2)
        )
      )

      val box      = new BackgroundRoundedPanel(5, new BorderLayout())
      val textArea = createReadOnlyTextArea(value)
      textArea.setName(valueName)
      box.setBackground(TagUI.backgroundColor)
      box.setBorder(JBUI.Borders.empty(5))
      box.add(textArea, BorderLayout.CENTER)

      val bottomInset = if idx == sections.length - 1 then 0 else 6
      panel.add(
        box,
        gbc(
          gridx = 0,
          gridy = rowBase + 1,
          weightx = 1.0,
          fill = GridBagConstraints.HORIZONTAL,
          insets = JBUI.insetsBottom(bottomInset)
        )
      )
    }

    panel
  }

  private def buildHackerRankCasesPanel(cases: List[HackerRankCaseRowView]): JComponent = {
    val container = new BackgroundRoundedPanel(8, new GridBagLayout())
    container.setName(ComponentNames.HackerRankCasesSlot)
    container.setBackground(TagUI.backgroundColor)
    container.setBorder(JBUI.Borders.empty(6, 8))

    cases.zipWithIndex.foreach { case (row, idx) =>
      val bottomInset = if idx == cases.length - 1 then 0 else 4

      val caseLabel = new JLabel(row.caseLabel)
      caseLabel.setName(s"${ComponentNames.HackerRankCasePrefix}$idx.label")

      val statusLabel = new JLabel(row.statusText)
      statusLabel.setName(s"${ComponentNames.HackerRankCasePrefix}$idx.status")
      statusLabel.setForeground(
        if row.isPassed then ColorUtils.SUCCESS_FOREGROUND else ColorUtils.ERROR_FOREGROUND
      )

      container.add(
        caseLabel,
        gbc(gridx = 0, gridy = idx, anchor = GridBagConstraints.WEST, insets = JBUI.insets(0, 0, bottomInset, 10))
      )
      container.add(
        statusLabel,
        gbc(
          gridx = 1,
          gridy = idx,
          weightx = 1.0,
          anchor = GridBagConstraints.WEST,
          fill = GridBagConstraints.HORIZONTAL,
          insets = JBUI.insets(0, 0, bottomInset, 8)
        )
      )

      row.timeText.foreach { time =>
        val timeLabel = new JLabel(time)
        timeLabel.setName(s"${ComponentNames.HackerRankCasePrefix}$idx.time")
        timeLabel.setForeground(ColorUtils.LABEL_GRAY_COLOR)
        container.add(
          timeLabel,
          gbc(gridx = 2, gridy = idx, anchor = GridBagConstraints.EAST, insets = JBUI.insetsBottom(bottomInset))
        )
      }
    }

    container
  }
}

object SubmissionDetailView {
  type CodeViewerFactory = (String, Language) => JComponent

  object ComponentNames {
    val Verdict                 = "submissionDetail.verdict"
    val Testcases               = "submissionDetail.testcases"
    val ViewInBrowser           = "submissionDetail.viewInBrowser"
    val SubmitDateTime          = "submissionDetail.submitDateTime"
    val MessagePane             = "submissionDetail.messagePane"
    val MessageText             = "submissionDetail.messageText"
    val PlatformSlot            = "submissionDetail.platformSlot"
    val LeetCodeMetricsSlot     = "submissionDetail.slot.leetcodeMetrics"
    val LeetCodeRuntimeValue    = "submissionDetail.slot.leetcodeMetrics.runtime"
    val LeetCodeMemoryValue     = "submissionDetail.slot.leetcodeMetrics.memory"
    val LeetCodeWrongAnswerSlot = "submissionDetail.slot.leetcodeWrongAnswer"
    val LeetCodeInputValue      = "submissionDetail.slot.leetcodeWrongAnswer.input"
    val LeetCodeOutputValue     = "submissionDetail.slot.leetcodeWrongAnswer.output"
    val LeetCodeExpectedValue   = "submissionDetail.slot.leetcodeWrongAnswer.expected"
    val LeetCodeStdoutValue     = "submissionDetail.slot.leetcodeWrongAnswer.stdout"
    val HackerRankCasesSlot     = "submissionDetail.slot.hackerRankCases"
    val HackerRankCasePrefix    = "submissionDetail.slot.hackerRankCases.case."
    val CodeLabel               = "submissionDetail.codeLabel"
    val Language                = "submissionDetail.language"
    val CodeViewerContainer     = "submissionDetail.codeViewerContainer"
  }

  def apply(
    detail: SubmissionDetail,
    onViewInBrowser: Option[String => Unit] = None,
    codeViewerFactory: CodeViewerFactory = createIntelliJCodeViewer
  ): SubmissionDetailView = {
    val view = new SubmissionDetailView(codeViewerFactory)
    view.render(detail, onViewInBrowser)
    view
  }

  def createIntelliJCodeViewer(code: String, language: Language): JComponent = {
    val normalizedCode = StringUtil.convertLineSeparators(Option(code).getOrElse(""))
    val document       = EditorFactory.getInstance().createDocument(normalizedCode)
    val fileType       = FileTypeManager.getInstance().getFileTypeByExtension(language.fileExt)
    val editorField    = new EditorTextField(document, null, fileType, true, false)
    editorField.setFont(EditorFontType.PLAIN.getGlobalFont)
    editorField.addSettingsProvider { editor =>
      editor.setVerticalScrollbarVisible(true)
      editor.setHorizontalScrollbarVisible(true)
      editor.getSettings.setLineNumbersShown(true)
      editor.setBackgroundColor(EditorFragmentComponent.getBackgroundColor(editor, false))
      editor.setBorder(new DarculaEditorTextFieldBorder(editorField, editor))
      editor.setHighlighter(
        ChallengeFileTemplateHighlighter.createLanguageEditorHighlighter(null, Some(language))
      )
    }
    editorField
  }

  private def createReadOnlyTextArea(text: String): JBTextArea = {
    val area = new JBTextArea(text)
    area.setEditable(false)
    area.setLineWrap(true)
    area.setWrapStyleWord(true)
    area.setOpaque(false)
    area.setMinimumSize(JBUI.emptySize())
    area
  }

  private def horizontalGlue(): JPanel = {
    val spacer = new JPanel()
    spacer.setOpaque(false)
    spacer
  }

  private def gbc(
    gridx: Int,
    gridy: Int,
    weightx: Double = 0.0,
    weighty: Double = 0.0,
    anchor: Int = GridBagConstraints.CENTER,
    fill: Int = GridBagConstraints.NONE,
    insets: java.awt.Insets = JBUI.emptyInsets()
  ): GridBagConstraints = {
    val c = new GridBagConstraints()
    c.gridx = gridx
    c.gridy = gridy
    c.weightx = weightx
    c.weighty = weighty
    c.anchor = anchor
    c.fill = fill
    c.insets = insets
    c
  }
}
