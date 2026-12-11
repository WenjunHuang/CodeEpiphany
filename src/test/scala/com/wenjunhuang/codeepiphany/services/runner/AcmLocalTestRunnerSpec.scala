package com.wenjunhuang.codeepiphany.services.runner

import cats.effect.{ IO, Ref }
import cats.effect.testing.scalatest.AsyncIOSpec
import cats.syntax.all.*
import com.wenjunhuang.codeepiphany.model.{ CodeDojo, Language }
import com.wenjunhuang.codeepiphany.settings.ChallengeSettings
import org.scalatest.OptionValues
import org.scalatest.freespec.AsyncFreeSpec
import org.scalatest.matchers.should.Matchers

import java.nio.file.Path
import java.util.concurrent.ConcurrentLinkedQueue
import scala.jdk.CollectionConverters.*

class AcmLocalTestRunnerSpec extends AsyncFreeSpec with AsyncIOSpec with Matchers with OptionValues {

  private final class RecordingLauncher(
    availableConfigTypes: Set[String],
    launchedRef: Ref[IO, List[AcmLocalRunPlan]],
    queriedConfigTypes: ConcurrentLinkedQueue[String]
  ) extends AcmRunConfigurationLauncher {
    override def isConfigurationTypeAvailable(configurationTypeId: String): Boolean = {
      queriedConfigTypes.add(configurationTypeId)
      availableConfigTypes.contains(configurationTypeId)
    }

    override def launch(plan: AcmLocalRunPlan): IO[Unit] =
      launchedRef.update(_ :+ plan)
  }

  private val AllPluginConfigTypes: Set[String] = Set(
    AcmLocalTestRunner.PythonConfigurationTypeId,
    AcmLocalTestRunner.JavaScratchConfigurationTypeId,
    AcmLocalTestRunner.CppFileConfigurationTypeId,
    AcmLocalTestRunner.GoApplicationConfigurationTypeId
  )

  private def makeHarness(
    availableConfigTypes: Set[String] = AllPluginConfigTypes
  ): IO[(AcmLocalTestRunner, Ref[IO, List[AcmLocalRunPlan]], ConcurrentLinkedQueue[String])] =
    for {
      launched <- Ref.of[IO, List[AcmLocalRunPlan]](Nil)
      queried   = new ConcurrentLinkedQueue[String]()
      launcher  = new RecordingLauncher(availableConfigTypes, launched, queried)
    } yield (new AcmLocalTestRunner(launcher), launched, queried)

  private def samplePath(parts: String*): Path =
    parts.foldLeft(Path.of(System.getProperty("java.io.tmpdir")).toAbsolutePath.normalize())(_.resolve(_))

  "AcmLocalTestRunner" - {

    "dojo and language eligibility matrix" - {
      "supports CodeForces, AtCoder, and LuoGu across Python, Java, C, C++, and Go" in {
        for {
          (runner, _, _) <- makeHarness()
        } yield {
          val expectedConfigTypes = Map(
            Language.Python -> AcmLocalTestRunner.PythonConfigurationTypeId,
            Language.Java   -> AcmLocalTestRunner.JavaScratchConfigurationTypeId,
            Language.C      -> AcmLocalTestRunner.CppFileConfigurationTypeId,
            Language.Cpp    -> AcmLocalTestRunner.CppFileConfigurationTypeId,
            Language.GO     -> AcmLocalTestRunner.GoApplicationConfigurationTypeId
          )

          for {
            dojo            <- List(CodeDojo.CodeForces, CodeDojo.AtCoder, CodeDojo.LuoGu)
            (lang, typeId)  <- expectedConfigTypes
          } {
            withClue(s"dojo=$dojo language=$lang: ") {
              AcmLocalTestRunner.isSupported(dojo, lang) shouldBe true
              AcmLocalTestRunner.configurationTypeIdFor(dojo, lang) shouldBe Some(typeId)
              runner.isAvailable(dojo, lang) shouldBe true
            }
          }
          succeed
        }
      }

      "rejects non-ACM dojos (LeetCode, LeetCodeCN, HackerRank) for all languages without querying IDE plugins" in {
        for {
          (runner, launchedRef, queried) <- makeHarness()
          nonAcmDojos                     = List(CodeDojo.LeetCode, CodeDojo.LeetCodeCN, CodeDojo.HackerRank)
          sourceFile                      = samplePath("leetcode", "TwoSum.py").toString
          outcomes <- (
            for {
              dojo <- nonAcmDojos
              lang <- AcmLocalTestRunner.SupportedLanguages.toList
            } yield {
              AcmLocalTestRunner.isSupported(dojo, lang) shouldBe false
              runner.isAvailable(dojo, lang) shouldBe false
              runner.run(
                AcmLocalRunRequest(
                  codeDojo = dojo,
                  language = lang,
                  runConfigurationTitle = "TwoSum",
                  sourceFilePath = sourceFile,
                  stdinContent = "1 2"
                )
              )
            }
          ).sequence
          launched <- launchedRef.get
        } yield {
          outcomes.foreach { outcome =>
            outcome shouldBe a[AcmLocalRunOutcome.UnsupportedDojoOrLanguage]
          }
          launched shouldBe empty
          queried.asScala.toList shouldBe empty
        }
      }

      "rejects unsupported languages on ACM dojos without launching" in {
        val unsupportedLanguages =
          Language.values.toList.filterNot(AcmLocalTestRunner.SupportedLanguages.contains)
        for {
          (runner, launchedRef, queried) <- makeHarness()
          sourceFile                      = samplePath("cf", "solution.rs").toString
          outcomes <- unsupportedLanguages.traverse { lang =>
            AcmLocalTestRunner.isSupported(CodeDojo.CodeForces, lang) shouldBe false
            runner.isAvailable(CodeDojo.CodeForces, lang) shouldBe false
            runner.run(
              AcmLocalRunRequest(
                codeDojo = CodeDojo.CodeForces,
                language = lang,
                runConfigurationTitle = "1000A",
                sourceFilePath = sourceFile,
                stdinContent = "42"
              )
            )
          }
          launched <- launchedRef.get
        } yield {
          outcomes.zip(unsupportedLanguages).foreach { case (outcome, lang) =>
            outcome shouldBe AcmLocalRunOutcome.UnsupportedDojoOrLanguage(CodeDojo.CodeForces, lang)
          }
          launched shouldBe empty
          queried.asScala.toList shouldBe empty
        }
      }
    }

    "missing IDE language plugin handling" - {
      "hides availability and returns MissingIdePlugin without launching when a language plugin is absent" in {
        for {
          (runner, launchedRef, _) <- makeHarness(availableConfigTypes = Set(AcmLocalTestRunner.JavaScratchConfigurationTypeId))
          pythonOutcome <- runner.run(
            AcmLocalRunRequest(
              codeDojo = CodeDojo.CodeForces,
              language = Language.Python,
              runConfigurationTitle = "1000A",
              sourceFilePath = samplePath("cf", "1000A.py").toString,
              stdinContent = "1 2\n"
            )
          )
          cppOutcome <- runner.run(
            AcmLocalRunRequest(
              codeDojo = CodeDojo.AtCoder,
              language = Language.Cpp,
              runConfigurationTitle = "abc350_a",
              sourceFilePath = samplePath("atcoder", "abc350_a.cc").toString,
              stdinContent = "ABC350\n"
            )
          )
          goOutcome <- runner.run(
            AcmLocalRunRequest(
              codeDojo = CodeDojo.LuoGu,
              language = Language.GO,
              runConfigurationTitle = "P1001",
              sourceFilePath = samplePath("luogu", "P1001.go").toString,
              stdinContent = "2 3\n"
            )
          )
          javaOutcome <- runner.run(
            AcmLocalRunRequest(
              codeDojo = CodeDojo.LuoGu,
              language = Language.Java,
              runConfigurationTitle = "P1001",
              sourceFilePath = samplePath("luogu", "P1001.java").toString,
              stdinContent = "2 3\n",
              sourceCode = Some("public class P1001 { public static void main(String[] args) {} }")
            )
          )
          launched <- launchedRef.get
        } yield {
          runner.isAvailable(CodeDojo.CodeForces, Language.Python) shouldBe false
          runner.isAvailable(CodeDojo.AtCoder, Language.Cpp) shouldBe false
          runner.isAvailable(CodeDojo.LuoGu, Language.GO) shouldBe false
          runner.isAvailable(CodeDojo.LuoGu, Language.Java) shouldBe true

          pythonOutcome shouldBe AcmLocalRunOutcome.MissingIdePlugin(
            Language.Python,
            AcmLocalTestRunner.PythonConfigurationTypeId
          )
          cppOutcome shouldBe AcmLocalRunOutcome.MissingIdePlugin(
            Language.Cpp,
            AcmLocalTestRunner.CppFileConfigurationTypeId
          )
          goOutcome shouldBe AcmLocalRunOutcome.MissingIdePlugin(
            Language.GO,
            AcmLocalTestRunner.GoApplicationConfigurationTypeId
          )
          javaOutcome shouldBe a[AcmLocalRunOutcome.Executed]
          launched should have size 1
          launched.head.configurationTypeId shouldBe AcmLocalTestRunner.JavaScratchConfigurationTypeId
        }
      }
    }

    "Java package and public class extraction" - {
      "extracts class name in the default package" in IO {
        val code =
          """import java.util.*;
            |public class Solution {
            |    public static void main(String[] args) {}
            |}
            |""".stripMargin
        AcmLocalTestRunner.extractJavaMainClassName(code) shouldBe "Solution"
      }

      "extracts fully qualified name for packaged classes with modifiers, generics, and extends/implements" in IO {
        val code =
          """package com.example.contest;
            |
            |import java.io.*;
            |
            |@SuppressWarnings({"unchecked", "rawtypes"})
            |public final class ProblemA<T> extends BaseSolver implements Runnable {
            |    public static void main(String[] args) {}
            |}
            |""".stripMargin
        AcmLocalTestRunner.extractJavaMainClassName(code) shouldBe "com.example.contest.ProblemA"
      }

      "handles modifier ordering and whitespace around package declarations" in IO {
        val code =
          """package
            |  org.atcoder . abc350 ;
            |final public class TaskD {
            |}
            |""".stripMargin
        AcmLocalTestRunner.extractJavaMainClassName(code) shouldBe "org.atcoder.abc350.TaskD"
      }

      "ignores inner public classes inside both public and non-public outer classes" in IO {
        val publicOuter =
          """package cf.round1;
            |public class Outer {
            |    public static class Inner {
            |        int x;
            |    }
            |    public class Nested {}
            |}
            |""".stripMargin

        val nonPublicOuterWithInner =
          """package cf.round2;
            |class Helper {
            |    public static class Pair {
            |        int a, b;
            |    }
            |}
            |""".stripMargin

        val helperBeforePublicMain =
          """class Helper {
            |    public static class Node {}
            |}
            |public class EntryPoint {
            |    public static void main(String[] args) {}
            |}
            |""".stripMargin

        AcmLocalTestRunner.extractJavaMainClassName(publicOuter) shouldBe "cf.round1.Outer"
        AcmLocalTestRunner.extractJavaMainClassName(nonPublicOuterWithInner) shouldBe "cf.round2.Main"
        AcmLocalTestRunner.extractJavaMainClassName(helperBeforePublicMain) shouldBe "EntryPoint"
      }

      "ignores package and class declarations inside comments, strings, and text blocks" in IO {
        val tripleQuote = "\"\"\""
        val code =
          s"""// package fake.line.comment;
             |/*
             | * package fake.block.comment;
             | * public class FakeBlockClass {}
             | */
             |class RealNonPublic {
             |    String s = "public class FakeStringClass {}";
             |    String escaped = "\\\\";
             |    String block = $tripleQuote
             |        package fake.textblock;
             |        public class FakeTextBlockClass {}
             |        $tripleQuote;
             |}
             |""".stripMargin
        AcmLocalTestRunner.extractJavaMainClassName(code) shouldBe "Main"
      }

      "does not confuse public interface, enum, or record with a subsequent non-public class" in IO {
        val code =
          """package demo;
            |public interface Solver {}
            |public enum Mode { FAST, SAFE }
            |public record Pair(int a, int b) {}
            |class NonPublicMain {}
            |""".stripMargin
        AcmLocalTestRunner.extractJavaMainClassName(code) shouldBe "demo.Main"
      }

      "falls back to Main when source code is empty or lacks a public class" in IO {
        AcmLocalTestRunner.extractJavaMainClassName("") shouldBe "Main"
        AcmLocalTestRunner.extractJavaMainClassName("class PackagePrivateOnly {}") shouldBe "Main"
        AcmLocalTestRunner.extractJavaMainClassName("package p.q;\nclass PackagePrivateOnly {}") shouldBe "p.q.Main"
      }
    }

    "stdin planning and active test case selection" - {
      "plans stdin file adjacent to the source file and preserves exact stdin content" in {
        val sourcePath = samplePath("codeepiphany", "cf", "1900A.py")
        val expectedStdinPath = sourcePath.getParent.resolve("1900A_test.txt")
        val multilineInput = "3\n1 2 3\n\n4 5 6\n"

        for {
          (runner, launchedRef, _) <- makeHarness()
          outcome <- runner.run(
            AcmLocalRunRequest(
              codeDojo = CodeDojo.CodeForces,
              language = Language.Python,
              runConfigurationTitle = "1900A",
              sourceFilePath = sourcePath.toString,
              stdinContent = multilineInput
            )
          )
          launched <- launchedRef.get
        } yield {
          outcome shouldBe a[AcmLocalRunOutcome.Executed]
          launched should have size 1
          launched.head.stdinFilePath shouldBe expectedStdinPath
          launched.head.stdinContent shouldBe multilineInput
        }
      }

      "falls back to source file stem when runConfigurationTitle is blank" in IO {
        val sourcePath = samplePath("codeepiphany", "luogu", "P1001.cpp")
        val plan = AcmLocalTestRunner.plan(
          AcmLocalRunRequest(
            codeDojo = CodeDojo.LuoGu,
            language = Language.Cpp,
            runConfigurationTitle = "   ",
            sourceFilePath = sourcePath.toString,
            stdinContent = "10 20"
          )
        )
        plan.map(_.configurationName) shouldBe Some("P1001")
        plan.map(_.stdinFilePath) shouldBe Some(sourcePath.getParent.resolve("P1001_test.txt"))
      }

      "selects the first configured test case, falling back to defaults or empty string" in IO {
        val tc1 = ChallengeSettings.TestCase("1 2\n", "3\n")
        val tc2 = ChallengeSettings.TestCase("4 5\n", "9\n")
        val def1 = ChallengeSettings.TestCase("10 20\n", "30\n")

        AcmLocalTestRunner.selectActiveTestCaseInput(List(tc1, tc2), List(def1)) shouldBe "1 2\n"
        AcmLocalTestRunner.selectActiveTestCaseInput(Nil, List(def1)) shouldBe "10 20\n"
        AcmLocalTestRunner.selectActiveTestCaseInput(Nil, Nil) shouldBe ""
        AcmLocalTestRunner.selectActiveTestCaseInput(List(ChallengeSettings.TestCase(null, "")), Nil) shouldBe ""
      }
    }

    "per-language run-configuration property specs" - {
      "plans PythonConfigurationType properties accurately" in {
        val sourcePath = samplePath("cf", "solution.py")
        val expectedStdin = sourcePath.getParent.resolve("solution_test.txt")

        for {
          (runner, launchedRef, _) <- makeHarness()
          outcome <- runner.run(
            AcmLocalRunRequest(
              codeDojo = CodeDojo.CodeForces,
              language = Language.Python,
              runConfigurationTitle = "solution",
              sourceFilePath = sourcePath.toString,
              stdinContent = "5\n"
            )
          )
          launched <- launchedRef.get
        } yield {
          outcome shouldBe AcmLocalRunOutcome.Executed(launched.head)
          val plan = launched.head
          plan.configurationTypeId shouldBe AcmLocalTestRunner.PythonConfigurationTypeId
          plan.configurationName shouldBe "solution"
          plan.properties shouldBe List(
            RunConfigPropertySpec("setRedirectInput", RunConfigPropertyValue.BoolValue(true)),
            RunConfigPropertySpec("setScriptName", RunConfigPropertyValue.StringValue(sourcePath.toString)),
            RunConfigPropertySpec("setInputFile", RunConfigPropertyValue.StringValue(expectedStdin.toString))
          )
        }
      }

      "plans Java Scratch properties accurately including decoded scratch URL with spaces, plus, and Unicode" in {
        val sourcePath = samplePath("atcoder dir", "A+B 问题.java")
        val expectedStdin = sourcePath.getParent.resolve("A+B 问题_test.txt")
        val javaSource =
          """package abc.contest;
            |public class Solver {
            |    public static void main(String[] args) {}
            |}
            |""".stripMargin

        for {
          (runner, launchedRef, _) <- makeHarness()
          outcome <- runner.run(
            AcmLocalRunRequest(
              codeDojo = CodeDojo.AtCoder,
              language = Language.Java,
              runConfigurationTitle = "A+B 问题",
              sourceFilePath = sourcePath.toString,
              stdinContent = "1 2\n",
              sourceCode = Some(javaSource)
            )
          )
          launched <- launchedRef.get
        } yield {
          outcome shouldBe AcmLocalRunOutcome.Executed(launched.head)
          val plan = launched.head
          plan.configurationTypeId shouldBe AcmLocalTestRunner.JavaScratchConfigurationTypeId
          plan.properties shouldBe List(
            RunConfigPropertySpec(
              "setRedirectInput",
              RunConfigPropertyValue.BoolValue(true),
              List("getInputRedirectOptions")
            ),
            RunConfigPropertySpec(
              "setRedirectInputPath",
              RunConfigPropertyValue.StringValue(expectedStdin.toString),
              List("getInputRedirectOptions")
            ),
            RunConfigPropertySpec("setMainClassName", RunConfigPropertyValue.StringValue("abc.contest.Solver")),
            RunConfigPropertySpec(
              "setScratchFileUrl",
              RunConfigPropertyValue.StringValue(AcmLocalTestRunner.toScratchFileUrl(sourcePath))
            )
          )

          val scratchUrl = plan.properties.collectFirst {
            case RunConfigPropertySpec("setScratchFileUrl", RunConfigPropertyValue.StringValue(url), Nil) => url
          }.value
          scratchUrl should startWith("file:")
          scratchUrl should include("atcoder dir")
          scratchUrl should include("A+B 问题.java")
          scratchUrl should not include "%20"
        }
      }

      "plans CppFileRunConfiguration properties accurately for both C and C++" in {
        val cPath   = samplePath("luogu", "p1001.c")
        val cppPath = samplePath("codeforces", "1900a.cc")

        for {
          (runner, launchedRef, _) <- makeHarness()
          cOutcome <- runner.run(
            AcmLocalRunRequest(
              codeDojo = CodeDojo.LuoGu,
              language = Language.C,
              runConfigurationTitle = "p1001",
              sourceFilePath = cPath.toString,
              stdinContent = "1 2"
            )
          )
          cppOutcome <- runner.run(
            AcmLocalRunRequest(
              codeDojo = CodeDojo.CodeForces,
              language = Language.Cpp,
              runConfigurationTitle = "1900a",
              sourceFilePath = cppPath.toString,
              stdinContent = "3 4"
            )
          )
          launched <- launchedRef.get
        } yield {
          cOutcome shouldBe a[AcmLocalRunOutcome.Executed]
          cppOutcome shouldBe a[AcmLocalRunOutcome.Executed]
          launched should have size 2

          val cPlan   = launched.head
          val cppPlan = launched(1)
          cPlan.configurationTypeId shouldBe AcmLocalTestRunner.CppFileConfigurationTypeId
          cPlan.properties shouldBe List(
            RunConfigPropertySpec("setRedirectInput", RunConfigPropertyValue.BoolValue(true)),
            RunConfigPropertySpec(
              "setRedirectInputPath",
              RunConfigPropertyValue.StringValue(cPath.getParent.resolve("p1001_test.txt").toString)
            ),
            RunConfigPropertySpec(
              "setSourceFile",
              RunConfigPropertyValue.StringValue(cPath.toString),
              List("getOptions")
            )
          )

          cppPlan.configurationTypeId shouldBe AcmLocalTestRunner.CppFileConfigurationTypeId
          cppPlan.properties shouldBe List(
            RunConfigPropertySpec("setRedirectInput", RunConfigPropertyValue.BoolValue(true)),
            RunConfigPropertySpec(
              "setRedirectInputPath",
              RunConfigPropertyValue.StringValue(cppPath.getParent.resolve("1900a_test.txt").toString)
            ),
            RunConfigPropertySpec(
              "setSourceFile",
              RunConfigPropertyValue.StringValue(cppPath.toString),
              List("getOptions")
            )
          )
        }
      }

      "plans GoApplicationRunConfiguration properties accurately" in {
        val goPath = samplePath("atcoder", "abc350_b.go")
        val expectedStdin = goPath.getParent.resolve("abc350_b_test.txt")

        for {
          (runner, launchedRef, _) <- makeHarness()
          outcome <- runner.run(
            AcmLocalRunRequest(
              codeDojo = CodeDojo.AtCoder,
              language = Language.GO,
              runConfigurationTitle = "abc350_b",
              sourceFilePath = goPath.toString,
              stdinContent = "2 1\n1\n"
            )
          )
          launched <- launchedRef.get
        } yield {
          outcome shouldBe AcmLocalRunOutcome.Executed(launched.head)
          val plan = launched.head
          plan.configurationTypeId shouldBe AcmLocalTestRunner.GoApplicationConfigurationTypeId
          plan.properties shouldBe List(
            RunConfigPropertySpec("setRedirectInput", RunConfigPropertyValue.BoolValue(true)),
            RunConfigPropertySpec("setRedirectInputPath", RunConfigPropertyValue.StringValue(expectedStdin.toString)),
            RunConfigPropertySpec("setFilePathsString", RunConfigPropertyValue.StringValue(goPath.toString))
          )
        }
      }
    }

    "reflective property application in IntelliJAcmRunConfigLauncher" - {
      "applies direct and nested reflective properties onto target configuration objects" in IO {
        class FakePythonConfig {
          var redirectInput: Boolean = false
          var scriptName: String     = ""
          var inputFile: String      = ""
          def setRedirectInput(v: Boolean): Unit = redirectInput = v
          def setScriptName(v: String): Unit     = scriptName = v
          def setInputFile(v: String): Unit      = inputFile = v
        }

        class FakeJavaRedirectOptions {
          var redirectInput: Boolean    = false
          var redirectInputPath: String = ""
          def setRedirectInput(v: Boolean): Unit    = redirectInput = v
          def setRedirectInputPath(v: String): Unit = redirectInputPath = v
        }

        class FakeJavaScratchConfig {
          private val options            = new FakeJavaRedirectOptions
          var mainClassName: String      = ""
          var scratchFileUrl: String     = ""
          def getInputRedirectOptions: FakeJavaRedirectOptions = options
          def setMainClassName(v: String): Unit  = mainClassName = v
          def setScratchFileUrl(v: String): Unit = scratchFileUrl = v
        }

        class FakeCppOptions {
          var sourceFile: String = ""
          def setSourceFile(v: String): Unit = sourceFile = v
        }

        class FakeCppConfig {
          private val options           = new FakeCppOptions
          var redirectInput: Boolean    = false
          var redirectInputPath: String = ""
          def getOptions: FakeCppOptions            = options
          def setRedirectInput(v: Boolean): Unit    = redirectInput = v
          def setRedirectInputPath(v: String): Unit = redirectInputPath = v
        }

        class FakeGoConfig {
          var redirectInput: Boolean    = false
          var redirectInputPath: String = ""
          var filePathsString: String   = ""
          def setRedirectInput(v: Boolean): Unit    = redirectInput = v
          def setRedirectInputPath(v: String): Unit = redirectInputPath = v
          def setFilePathsString(v: String): Unit   = filePathsString = v
        }

        val pyPlan = AcmLocalTestRunner
          .plan(
            AcmLocalRunRequest(CodeDojo.CodeForces, Language.Python, "a", samplePath("a.py").toString, "1")
          )
          .get
        val pyConfig = new FakePythonConfig
        IntelliJAcmRunConfigLauncher.applyProperties(pyConfig, pyPlan.properties)
        pyConfig.redirectInput shouldBe true
        pyConfig.scriptName shouldBe samplePath("a.py").toString
        pyConfig.inputFile shouldBe samplePath("a_test.txt").toString

        val javaPlan = AcmLocalTestRunner
          .plan(
            AcmLocalRunRequest(
              CodeDojo.AtCoder,
              Language.Java,
              "Main",
              samplePath("Main.java").toString,
              "2",
              Some("package p; public class Solution {}")
            )
          )
          .get
        val javaConfig = new FakeJavaScratchConfig
        IntelliJAcmRunConfigLauncher.applyProperties(javaConfig, javaPlan.properties)
        javaConfig.getInputRedirectOptions.redirectInput shouldBe true
        javaConfig.getInputRedirectOptions.redirectInputPath shouldBe samplePath("Main_test.txt").toString
        javaConfig.mainClassName shouldBe "p.Solution"
        javaConfig.scratchFileUrl shouldBe AcmLocalTestRunner.toScratchFileUrl(samplePath("Main.java"))

        val cppPlan = AcmLocalTestRunner
          .plan(
            AcmLocalRunRequest(CodeDojo.LuoGu, Language.Cpp, "b", samplePath("b.cc").toString, "3")
          )
          .get
        val cppConfig = new FakeCppConfig
        IntelliJAcmRunConfigLauncher.applyProperties(cppConfig, cppPlan.properties)
        cppConfig.redirectInput shouldBe true
        cppConfig.redirectInputPath shouldBe samplePath("b_test.txt").toString
        cppConfig.getOptions.sourceFile shouldBe samplePath("b.cc").toString

        val goPlan = AcmLocalTestRunner
          .plan(
            AcmLocalRunRequest(CodeDojo.CodeForces, Language.GO, "c", samplePath("c.go").toString, "4")
          )
          .get
        val goConfig = new FakeGoConfig
        IntelliJAcmRunConfigLauncher.applyProperties(goConfig, goPlan.properties)
        goConfig.redirectInput shouldBe true
        goConfig.redirectInputPath shouldBe samplePath("c_test.txt").toString
        goConfig.filePathsString shouldBe samplePath("c.go").toString
      }

      "fails clearly when a reflective nested getter returns null" in IO {
        class BrokenConfig {
          def getOptions: AnyRef = null
        }

        val err = intercept[IllegalStateException] {
          IntelliJAcmRunConfigLauncher.applyProperties(
            new BrokenConfig,
            List(
              RunConfigPropertySpec("setSourceFile", RunConfigPropertyValue.StringValue("a.cc"), List("getOptions"))
            )
          )
        }
        err.getMessage should include("getOptions")
      }
    }
  }
}
