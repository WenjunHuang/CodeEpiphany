package com.wenjunhuang.codeepiphany.services.template

import com.intellij.openapi.options.ConfigurationException
import com.wenjunhuang.codeepiphany.model.{ CodeDojo, Constants, Language, LanguageVersion }
import com.wenjunhuang.codeepiphany.services.BaseOpenChallengeService
import com.wenjunhuang.codeepiphany.settings.dojo.{ BaseCodeDojoSettings, SettingsTabPanel }
import org.scalatest.EitherValues
import org.scalatest.freespec.AnyFreeSpec
import org.scalatest.matchers.should.Matchers

import java.io.File
import java.nio.file.{ Files, Path }
import java.time.{ Clock, Instant, ZoneId, ZoneOffset }
import java.util as ju
import scala.beans.BeanProperty
import scala.collection.mutable.ListBuffer
import scala.jdk.CollectionConverters.*

final case class SampleChallenge(
  @BeanProperty slug: String = "two-sum",
  @BeanProperty name: String = "Two Sum",
  @BeanProperty title: String = "1. Two Sum",
  @BeanProperty contestId: String = "abc390",
  @BeanProperty problemIndex: String = "G",
  @BeanProperty code: String = "class Solution {}"
)

class ChallengeTemplateRendererSpec extends AnyFreeSpec with Matchers with EitherValues {

  private val fixedUtcClock: Clock =
    Clock.fixed(Instant.parse("2025-03-14T09:26:53Z"), ZoneOffset.UTC)

  private val fixedTokyoClock: Clock =
    Clock.fixed(Instant.parse("2025-03-14T09:26:53Z"), ZoneId.of("Asia/Tokyo"))

  private def withTempDir(f: Path => Unit): Unit = {
    val dir = Files.createTempDirectory("codeepiphany-template-spec-")
    try f(dir)
    finally {
      val stream = Files.walk(dir)
      try {
        stream.iterator().asScala.toList.reverse.foreach(Files.deleteIfExists)
      } finally stream.close()
    }
  }

  "ChallengeTemplateRenderer" - {

    "filename and multi-segment path rendering" - {
      "splits subdirectories with POSIX forward slashes and appends language file extension" in {
        val renderer  = new ChallengeTemplateRenderer(clock = fixedUtcClock)
        val challenge = SampleChallenge(contestId = "abc390", name = "Permutation Concatenation")

        val rendered = renderer
          .renderFilePath(
            "atcoder/${challenge.contestId}/$!velocity.camelCaseName($challenge.name)",
            Language.Cpp,
            challenge
          )
          .value

        rendered.segments shouldBe List("atcoder", "abc390", "PermutationConcatenation")
        rendered.fileExt shouldBe "cc"
        rendered.relativePath("/") shouldBe "atcoder/abc390/PermutationConcatenation.cc"
        rendered.relativePath("\\") shouldBe "atcoder\\abc390\\PermutationConcatenation.cc"
      }

      "splits subdirectories with Windows backslashes and mixed separators identically" in {
        val renderer  = new ChallengeTemplateRenderer(clock = fixedUtcClock)
        val challenge = SampleChallenge(contestId = "round-900", slug = "median-of-two-sorted-arrays")

        val windowsRendered = renderer
          .renderFilePath(
            "codeforces\\${challenge.contestId}\\$!velocity.snakeCaseName($challenge.slug)",
            Language.Python,
            challenge
          )
          .value

        val mixedRendered = renderer
          .renderFilePath(
            "codeforces/${challenge.contestId}\\$!velocity.snakeCaseName($challenge.slug)",
            Language.Python,
            challenge
          )
          .value

        windowsRendered shouldBe mixedRendered
        windowsRendered.segments shouldBe List("codeforces", "round-900", "median_of_two_sorted_arrays")
        windowsRendered.relativePath("/") shouldBe "codeforces/round-900/median_of_two_sorted_arrays.py"
      }

      "strips leading, trailing, repeated, and whitespace-only empty path segments" in {
        val renderer  = new ChallengeTemplateRenderer(clock = fixedUtcClock)
        val challenge = SampleChallenge(slug = "two-sum")

        val rendered = renderer
          .renderFilePath(
            "/leetcode///   \\\\arrays\\/${velocity.camelCaseName($challenge.slug)}//",
            Language.Java,
            challenge
          )
          .value

        rendered.segments shouldBe List("leetcode", "arrays", "TwoSum")
        rendered.relativePath("/") shouldBe "leetcode/arrays/TwoSum.java"
      }

      "falls back to unnamed_file when template is blank or contains only separators" in {
        val renderer  = new ChallengeTemplateRenderer(clock = fixedUtcClock)
        val challenge = SampleChallenge()

        renderer.renderFilePath("", Language.Java, challenge).value shouldBe
          RenderedFilePath(List("unnamed_file"), "java")
        renderer.renderFilePath("   ", Language.Java, challenge).value shouldBe
          RenderedFilePath(List("unnamed_file"), "java")
        renderer.renderFilePath("///\\\\\\", Language.Java, challenge).value shouldBe
          RenderedFilePath(List("unnamed_file"), "java")
      }

      "sanitizes OS illegal characters, control characters, and leading/trailing dots per segment" in {
        val renderer = new ChallengeTemplateRenderer(clock = fixedUtcClock)
        val challenge = SampleChallenge(
          contestId = "..contest:1*2?..",
          name = "A/B\\C:D*E?F\"G<H>I|J\u0000\u0007\n\t"
        )

        val rendered = renderer
          .renderFilePath("${challenge.contestId}/${challenge.name}", Language.Kotlin, challenge)
          .value

        // Slashes inside evaluated challenge values are sanitized within a single segment (no extra subdirectory)
        rendered.segments shouldBe List("contest12", "ABCDEFGHIJ")
        rendered.relativePath("/") shouldBe "contest12/ABCDEFGHIJ.kt"
      }

      "sanitizes dot-only, traversal, and illegal-only segments to unnamed_file" in {
        ChallengeTemplateRenderer.sanitizeFilename(null) shouldBe "unnamed_file"
        ChallengeTemplateRenderer.sanitizeFilename("") shouldBe "unnamed_file"
        ChallengeTemplateRenderer.sanitizeFilename("   ") shouldBe "unnamed_file"
        ChallengeTemplateRenderer.sanitizeFilename(".") shouldBe "unnamed_file"
        ChallengeTemplateRenderer.sanitizeFilename("..") shouldBe "unnamed_file"
        ChallengeTemplateRenderer.sanitizeFilename("...") shouldBe "unnamed_file"
        ChallengeTemplateRenderer.sanitizeFilename(" . . ") shouldBe "unnamed_file"
        ChallengeTemplateRenderer.sanitizeFilename("""\/:*?"<>|""") shouldBe "unnamed_file"
        ChallengeTemplateRenderer.sanitizeFilename(".hidden.") shouldBe "hidden"
        ChallengeTemplateRenderer.sanitizeFilename("  . file.v2 . ") shouldBe "file.v2"
        ChallengeTemplateRenderer.sanitizeFilename("""a\b/c:d*e?f"g<h>i|j""") shouldBe "abcdefghij"
        ChallengeTemplateRenderer.sanitizeFilename("[THUPC 2025 初赛] 检查站") shouldBe "[THUPC 2025 初赛] 检查站"
      }

      "produces identical relative paths for Settings preview and challenge file creation" in {
        val renderer = new ChallengeTemplateRenderer(clock = fixedUtcClock)
        val challenge = SampleChallenge(
          contestId = "  div2: 950? ",
          name = "A/B * Hard?"
        )
        val fileNameTemplate = "/cf//${challenge.contestId}\\${challenge.name}/"
        val codeTemplate     = "${beginRegion}\n// $!velocity.dateTime()\n${endRegion}"

        val previewRelativePath = renderer.renderFilePath(fileNameTemplate, Language.GO, challenge).value.relativePath
        val renderedChallenge   = renderer.renderChallenge(fileNameTemplate, codeTemplate, Language.GO, challenge).value

        withTempDir { sourceDir =>
          val resolvedFile = renderedChallenge.filePath.resolveIn(sourceDir.toFile)
          val relativeOnDisk = sourceDir.toAbsolutePath.normalize().relativize(resolvedFile.toPath).toString

          previewRelativePath shouldBe relativeOnDisk
          resolvedFile shouldBe new File(sourceDir.toFile, s"cf${File.separator}div2 950${File.separator}AB  Hard.go").getAbsoluteFile
        }
      }
    }

    "code rendering, Velocity helpers, and injectable clock" - {
      "renders deterministic dateTime() from the injected clock and zone" in {
        val utcRenderer   = new ChallengeTemplateRenderer(clock = fixedUtcClock)
        val tokyoRenderer = new ChallengeTemplateRenderer(clock = fixedTokyoClock)
        val challenge     = SampleChallenge(slug = "hello-world")
        val template      = "// Created: $!velocity.dateTime()\n// Slug: $challenge.slug"

        utcRenderer.renderCode(template, Language.Java, challenge).value shouldBe
          "// Created: 2025-03-14 09:26:53\n// Slug: hello-world"

        tokyoRenderer.renderCode(template, Language.Java, challenge).value shouldBe
          "// Created: 2025-03-14 18:26:53\n// Slug: hello-world"
      }

      "exposes beginRegion, endRegion, challenge, and all $velocity naming helpers" in {
        val renderer  = new ChallengeTemplateRenderer(clock = fixedUtcClock)
        val challenge = SampleChallenge(name = "hello there my_good-friend", slug = "CamelCaseName")
        val template =
          """${beginRegion}
            |camel=$!velocity.camelCaseName($challenge.name)
            |small=$!velocity.smallCamelCaseName($challenge.name)
            |snake=$!velocity.snakeCaseName($challenge.slug)
            |slug=$!velocity.slugify($challenge.name)
            |raw=$velocity
            |${endRegion}""".stripMargin

        val pyCode = renderer.renderCode(template, Language.Python, challenge).value
        pyCode shouldBe
          s"""#${Constants.SUBMIT_CODE_REGION_BEGIN}
             |camel=HelloThereMyGoodFriend
             |small=helloThereMyGoodFriend
             |snake=camel_case_name
             |slug=hello-there-my-good-friend
             |raw=
             |#${Constants.SUBMIT_CODE_REGION_END}""".stripMargin

        val ocamlCode = renderer.renderCode("${beginRegion}\n${endRegion}", Language.OCaml, challenge).value
        ocamlCode shouldBe
          s"(*${Constants.SUBMIT_CODE_REGION_BEGIN}*)\n(*${Constants.SUBMIT_CODE_REGION_END}*)"
      }

      "handles null and empty inputs cleanly in string transformation helpers" in {
        ChallengeTemplateRenderer.camelCaseName(null) shouldBe ""
        ChallengeTemplateRenderer.camelCaseName("") shouldBe ""
        ChallengeTemplateRenderer.smallCamelCaseName(null) shouldBe ""
        ChallengeTemplateRenderer.smallCamelCaseName("") shouldBe ""
        ChallengeTemplateRenderer.snakeCaseName(null) shouldBe ""
        ChallengeTemplateRenderer.slugify(null) shouldBe ""
        ChallengeTemplateRenderer.slugify("Permutation Concatenation") shouldBe "permutation-concatenation"
      }
    }

    "Velocity syntax error handling" - {
      "returns Left with parse error details for malformed code templates" in {
        val renderer  = new ChallengeTemplateRenderer(clock = fixedUtcClock)
        val challenge = SampleChallenge()

        val result = renderer.renderCode("#if($challenge.name\nunclosed directive", Language.Java, challenge)
        result.isLeft shouldBe true
        result.left.value.getMessage should not be empty
      }

      "returns Left when any path segment in a filename template has invalid Velocity syntax" in {
        val renderer  = new ChallengeTemplateRenderer(clock = fixedUtcClock)
        val challenge = SampleChallenge()

        val singleSegment = renderer.renderFilePath("#foreach($x in", Language.Java, challenge)
        singleSegment.isLeft shouldBe true
        singleSegment.left.value.getMessage should not be empty

        val multiSegment = renderer.renderFilePath("valid_dir/#if($challenge.slug", Language.Java, challenge)
        multiSegment.isLeft shouldBe true
        multiSegment.left.value.getMessage should not be empty

        val challengeResult =
          renderer.renderChallenge("valid_dir/#if($challenge.slug", "ok", Language.Java, challenge)
        challengeResult.isLeft shouldBe true
      }
    }

    "3-tier default .ft template fallback lookup" - {
      "prefers tier 1 (versioned) over tier 2 (language fallback) over tier 3 (generic default)" in {
        val probed = ListBuffer.empty[String]
        val resources = Map(
          "/templates/leetcode/code/py3.ft"    -> "tier1-versioned\r\nline2",
          "/templates/leetcode/code/py.ft"     -> "tier2-language\r\nline2",
          "/templates/code.ft"                 -> "tier3-generic\r\nline2",
          "/templates/leetcode/filename/py3.ft" -> "ver_\r\nname",
          "/templates/leetcode/filename/py.ft"  -> "lang_\r\nname",
          "/templates/filename.ft"              -> "generic_\r\nname"
        )

        val renderer = new ChallengeTemplateRenderer(
          clock = fixedUtcClock,
          resourceLoader = path => {
            probed += path
            resources.get(path)
          }
        )

        // Tier 1 hit (stops immediately without probing Tier 2 or Tier 3)
        probed.clear()
        renderer
          .loadDefaultCodeTemplate(CodeDojo.LeetCode, Language.Python, LanguageVersion.SpecificVersion("3"))
          .value shouldBe "tier1-versioned\nline2"
        probed.toList shouldBe List("/templates/leetcode/code/py3.ft")

        // Tier 1 filename hit joins lines with ""
        probed.clear()
        renderer
          .loadDefaultFileNameTemplate(CodeDojo.LeetCode, Language.Python, LanguageVersion.SpecificVersion("3"))
          .value shouldBe "ver_name"
        probed.toList shouldBe List("/templates/leetcode/filename/py3.ft")

        // Tier 2 hit when versioned template does not exist
        probed.clear()
        renderer
          .loadDefaultCodeTemplate(CodeDojo.LeetCode, Language.Python, LanguageVersion.SpecificVersion("2"))
          .value shouldBe "tier2-language\nline2"
        probed.toList shouldBe List("/templates/leetcode/code/py2.ft", "/templates/leetcode/code/py.ft")

        // Tier 2 direct hit when version is AnyVersion (no duplicate versioned probe)
        probed.clear()
        renderer
          .loadDefaultFileNameTemplate(CodeDojo.LeetCode, Language.Python, LanguageVersion.AnyVersion)
          .value shouldBe "lang_name"
        probed.toList shouldBe List("/templates/leetcode/filename/py.ft")

        // Tier 3 hit when neither versioned nor language-specific template exists
        probed.clear()
        renderer
          .loadDefaultCodeTemplate(CodeDojo.CodeForces, Language.Rust, LanguageVersion.SpecificVersion("1.75"))
          .value shouldBe "tier3-generic\nline2"
        probed.toList shouldBe List(
          "/templates/codeforces/code/rs1.75.ft",
          "/templates/codeforces/code/rs.ft",
          "/templates/code.ft"
        )

        probed.clear()
        renderer
          .loadDefaultFileNameTemplate(CodeDojo.AtCoder, Language.Cpp, LanguageVersion.SpecificVersion("20"))
          .value shouldBe "generic_name"
        probed.toList shouldBe List(
          "/templates/atcoder/filename/cc20.ft",
          "/templates/atcoder/filename/cc.ft",
          "/templates/filename.ft"
        )
      }

      "returns Left when none of the 3 fallback tiers exist" in {
        val renderer = new ChallengeTemplateRenderer(clock = fixedUtcClock, resourceLoader = _ => None)
        val result =
          renderer.loadDefaultCodeTemplate(CodeDojo.AtCoder, Language.Java, LanguageVersion.SpecificVersion("17"))
        result.isLeft shouldBe true
        result.left.value shouldBe a[IllegalStateException]
      }

      "resolves real bundled classpath .ft resources including versions containing slashes" in {
        val renderer = new ChallengeTemplateRenderer(clock = fixedUtcClock)

        // Tier 2 real classpath hit for AtCoder Python whose version string includes '/'
        val atCoderPy = renderer
          .loadDefaultCodeTemplate(
            CodeDojo.AtCoder,
            Language.Python,
            LanguageVersion.SpecificVersion("3.10.10(Mambaforge / CPython)")
          )
          .value
        atCoderPy should include("def main():")
        atCoderPy should not include "\r"

        // Tier 3 real classpath fallback for CodeForces Python code template (/templates/code.ft)
        val cfPy = renderer
          .loadDefaultCodeTemplate(CodeDojo.CodeForces, Language.Python, LanguageVersion.SpecificVersion("3.8.10"))
          .value
        cfPy shouldBe "${beginRegion}\n\n${endRegion}"

        // Tier 2 real classpath hit for LeetCode Java filename template
        val lcJavaFileName = renderer
          .loadDefaultFileNameTemplate(CodeDojo.LeetCode, Language.Java, LanguageVersion.AnyVersion)
          .value
        lcJavaFileName shouldBe "${velocity.camelCaseName(${challenge.slug})}"

        // Tier 3 real classpath fallback for AtCoder filename template (/templates/filename.ft) joined as single line
        val atCoderFileName = renderer
          .loadDefaultFileNameTemplate(CodeDojo.AtCoder, Language.Cpp, LanguageVersion.SpecificVersion("20"))
          .value
        atCoderFileName should not include "\n"
        atCoderFileName should not include "\r"

        // Evaluating the loaded default filename template works cleanly through renderFilePath
        renderer
          .renderFilePath(atCoderFileName, Language.Cpp, SampleChallenge(slug = null, name = "Permutation Concatenation"))
          .value
          .relativePath("/") shouldBe "PermutationConcatenation.cc"

        // Fallback "Unknown" branch sanitizes surrounding quotes consistently
        renderer
          .renderFilePath(atCoderFileName, Language.Cpp, SampleChallenge(slug = null, name = null, title = null))
          .value
          .relativePath("/") shouldBe "Unknown.cc"
      }
    }

    "pure settings validation (BaseOpenChallengeService.isSettingsValid)" - {
      def makeState(
        sourceFolder: Option[String],
        language: Option[Language] = Some(Language.Java),
        languageVersion: Option[LanguageVersion] = Some(LanguageVersion.SpecificVersion("17")),
        fileNameTemplate: Option[String] = Some("${challenge.slug}"),
        codeTemplate: Option[String] = Some("${beginRegion}\n${endRegion}")
      ): BaseCodeDojoSettings.LanguageSettingsState = {
        val state = new BaseCodeDojoSettings.LanguageSettingsState
        state.sourceFolder = sourceFolder
        state.language = language
        state.languageVersion = languageVersion
        state.fileNameTemplate = fileNameTemplate
        state.codeTemplate = codeTemplate
        state
      }

      "validates non-existent source folders without creating directories on disk" in {
        withTempDir { tempDir =>
          val nestedNonExistent = tempDir.resolve("not-created-yet").resolve("leetcode")
          Files.exists(nestedNonExistent) shouldBe false

          val state = makeState(sourceFolder = Some(nestedNonExistent.toString))
          BaseOpenChallengeService.isSettingsValid(
            state,
            Language.Java,
            LanguageVersion.SpecificVersion("17")
          ) shouldBe true

          // Pure validation must NOT have created the directory on disk
          Files.exists(nestedNonExistent) shouldBe false
          Files.exists(tempDir.resolve("not-created-yet")) shouldBe false
        }
      }

      "accepts an existing directory and rejects existing regular files or children of regular files" in {
        withTempDir { tempDir =>
          val existingFile = Files.createFile(tempDir.resolve("regular.txt"))

          BaseOpenChallengeService.isSettingsValid(
            makeState(sourceFolder = Some(tempDir.toString)),
            Language.Java,
            LanguageVersion.SpecificVersion("17")
          ) shouldBe true

          BaseOpenChallengeService.isSettingsValid(
            makeState(sourceFolder = Some(existingFile.toString)),
            Language.Java,
            LanguageVersion.SpecificVersion("17")
          ) shouldBe false

          BaseOpenChallengeService.isSettingsValid(
            makeState(sourceFolder = Some(existingFile.resolve("child").toString)),
            Language.Java,
            LanguageVersion.SpecificVersion("17")
          ) shouldBe false
        }
      }

      "rejects missing/blank fields, invalid path syntax, and mismatched language or version" in {
        withTempDir { tempDir =>
          val dir = Some(tempDir.toString)
          val ver = LanguageVersion.SpecificVersion("17")

          BaseOpenChallengeService.isSettingsValid(makeState(sourceFolder = None), Language.Java, ver) shouldBe false
          BaseOpenChallengeService.isSettingsValid(makeState(sourceFolder = Some("   ")), Language.Java, ver) shouldBe false
          BaseOpenChallengeService.isSettingsValid(makeState(sourceFolder = Some("bad\u0000path")), Language.Java, ver) shouldBe false
          BaseOpenChallengeService.isSettingsValid(makeState(dir, fileNameTemplate = None), Language.Java, ver) shouldBe false
          BaseOpenChallengeService.isSettingsValid(makeState(dir, fileNameTemplate = Some("  ")), Language.Java, ver) shouldBe false
          BaseOpenChallengeService.isSettingsValid(makeState(dir, codeTemplate = None), Language.Java, ver) shouldBe false
          BaseOpenChallengeService.isSettingsValid(makeState(dir, codeTemplate = Some("")), Language.Java, ver) shouldBe false
          BaseOpenChallengeService.isSettingsValid(makeState(dir, language = Some(Language.Python)), Language.Java, ver) shouldBe false
          BaseOpenChallengeService.isSettingsValid(
            makeState(dir, languageVersion = Some(LanguageVersion.SpecificVersion("21"))),
            Language.Java,
            ver
          ) shouldBe false
        }
      }
    }

    "SettingsTabPanel.applySettings ConfigurationException propagation" - {
      "commits all tabs and publishes change notification when every panel is valid" in {
        val settings = new BaseCodeDojoSettings.CodeDojoSettingsState
        settings.descriptionCSS = "old-css"
        val invalidTabs = ListBuffer.empty[(Language, LanguageVersion)]
        var appliedCount = 0

        val javaKey = (Language.Java, LanguageVersion.SpecificVersion("17"))
        val pyKey   = (Language.Python, LanguageVersion.AnyVersion)

        SettingsTabPanel.applySettings[String](
          settings = settings,
          languagePanels = Seq(javaKey -> "java-panel", pyKey -> "py-panel"),
          applyLanguagePanel = (panel, state) => {
            state.sourceFolder = Some(s"/src/$panel")
            state.fileNameTemplate = Some("${challenge.slug}")
            state.codeTemplate = Some("${beginRegion}\n${endRegion}")
          },
          applyGeneralSettings = s => s.descriptionCSS = "new-css",
          onInvalidLanguageTab = key => invalidTabs += key,
          onApplied = () => appliedCount += 1
        )

        invalidTabs shouldBe empty
        appliedCount shouldBe 1
        settings.descriptionCSS shouldBe "new-css"
        settings.languageSettings.asScala.map(_.sourceFolder).toList shouldBe List(
          Some("/src/java-panel"),
          Some("/src/py-panel")
        )
      }

      "propagates ConfigurationException, selects the failing tab, and leaves settings untouched on invalid tab" in {
        val existingState = new BaseCodeDojoSettings.LanguageSettingsState
        existingState.sourceFolder = Some("/existing")
        val settings = new BaseCodeDojoSettings.CodeDojoSettingsState
        settings.descriptionCSS = "original-css"
        settings.languageSettings = new ju.ArrayList(List(existingState).asJava)

        val selectedInvalidTabs = ListBuffer.empty[(Language, LanguageVersion)]
        var appliedCount        = 0

        val javaKey = (Language.Java, LanguageVersion.SpecificVersion("17"))
        val pyKey   = (Language.Python, LanguageVersion.SpecificVersion("3"))

        val ex = intercept[ConfigurationException] {
          SettingsTabPanel.applySettings[Boolean](
            settings = settings,
            languagePanels = Seq(javaKey -> true, pyKey -> false),
            applyLanguagePanel = (isValid, state) => {
              if isValid then state.sourceFolder = Some("/new-java")
              else throw new ConfigurationException("Source folder cannot be empty")
            },
            applyGeneralSettings = s => s.descriptionCSS = "mutated-css",
            onInvalidLanguageTab = key => selectedInvalidTabs += key,
            onApplied = () => appliedCount += 1
          )
        }

        ex.getMessageHtml.toString shouldBe "Source folder cannot be empty"
        selectedInvalidTabs.toList shouldBe List(pyKey)
        appliedCount shouldBe 0
        settings.descriptionCSS shouldBe "original-css"
        settings.languageSettings.asScala.map(_.sourceFolder).toList shouldBe List(Some("/existing"))
      }

      "propagates ConfigurationException from general settings without updating languageSettings or notifying" in {
        val existingState = new BaseCodeDojoSettings.LanguageSettingsState
        existingState.sourceFolder = Some("/existing")
        val settings = new BaseCodeDojoSettings.CodeDojoSettingsState
        settings.descriptionCSS = "original-css"
        settings.languageSettings = new ju.ArrayList(List(existingState).asJava)

        var appliedCount = 0
        val javaKey      = (Language.Java, LanguageVersion.SpecificVersion("17"))

        val ex = intercept[ConfigurationException] {
          SettingsTabPanel.applySettings[Unit](
            settings = settings,
            languagePanels = Seq(javaKey -> ()),
            applyLanguagePanel = (_, state) => state.sourceFolder = Some("/updated"),
            applyGeneralSettings = _ => throw new ConfigurationException("Invalid general settings"),
            onInvalidLanguageTab = _ => fail("Should not select a language tab on general settings error"),
            onApplied = () => appliedCount += 1
          )
        }

        ex.getMessageHtml.toString shouldBe "Invalid general settings"
        appliedCount shouldBe 0
        settings.descriptionCSS shouldBe "original-css"
        settings.languageSettings.asScala.map(_.sourceFolder).toList shouldBe List(Some("/existing"))
      }
    }
  }
}
