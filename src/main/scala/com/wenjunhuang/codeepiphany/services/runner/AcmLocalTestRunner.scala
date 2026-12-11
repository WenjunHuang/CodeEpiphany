package com.wenjunhuang.codeepiphany.services.runner

import cats.effect.IO
import com.wenjunhuang.codeepiphany.model.{ CodeDojo, Language }
import com.wenjunhuang.codeepiphany.settings.ChallengeSettings

import java.nio.file.Path

enum RunConfigPropertyValue {
  case BoolValue(value: Boolean)
  case StringValue(value: String)
}

final case class RunConfigPropertySpec(
  setterName: String,
  value: RunConfigPropertyValue,
  targetGetterPath: List[String] = Nil
)

final case class AcmLocalRunPlan(
  configurationTypeId: String,
  configurationName: String,
  stdinFilePath: Path,
  stdinContent: String,
  properties: List[RunConfigPropertySpec]
)

final case class AcmLocalRunRequest(
  codeDojo: CodeDojo,
  language: Language,
  runConfigurationTitle: String,
  sourceFilePath: String,
  stdinContent: String,
  sourceCode: Option[String] = None
)

enum AcmLocalRunOutcome {
  case Executed(plan: AcmLocalRunPlan)
  case UnsupportedDojoOrLanguage(codeDojo: CodeDojo, language: Language)
  case MissingIdePlugin(language: Language, configurationTypeId: String)
}

trait AcmRunConfigurationLauncher {
  def isConfigurationTypeAvailable(configurationTypeId: String): Boolean
  def launch(plan: AcmLocalRunPlan): IO[Unit]
}

class AcmLocalTestRunner(private val launcher: AcmRunConfigurationLauncher) {

  def isAvailable(codeDojo: CodeDojo, language: Language): Boolean =
    AcmLocalTestRunner
      .configurationTypeIdFor(codeDojo, language)
      .exists(launcher.isConfigurationTypeAvailable)

  def run(request: AcmLocalRunRequest): IO[AcmLocalRunOutcome] =
    AcmLocalTestRunner.configurationTypeIdFor(request.codeDojo, request.language) match {
      case None =>
        IO.pure(AcmLocalRunOutcome.UnsupportedDojoOrLanguage(request.codeDojo, request.language))
      case Some(configTypeId) =>
        if !launcher.isConfigurationTypeAvailable(configTypeId) then
          IO.pure(AcmLocalRunOutcome.MissingIdePlugin(request.language, configTypeId))
        else
          AcmLocalTestRunner.plan(request) match {
            case Some(runPlan) =>
              launcher.launch(runPlan).as(AcmLocalRunOutcome.Executed(runPlan))
            case None =>
              IO.pure(AcmLocalRunOutcome.UnsupportedDojoOrLanguage(request.codeDojo, request.language))
          }
    }
}

object AcmLocalTestRunner {
  val PythonConfigurationTypeId        = "PythonConfigurationType"
  val JavaScratchConfigurationTypeId   = "Java Scratch"
  val CppFileConfigurationTypeId       = "CppFileRunConfiguration"
  val GoApplicationConfigurationTypeId = "GoApplicationRunConfiguration"
  val DefaultJavaMainClassName         = "Main"

  val SupportedDojos: Set[CodeDojo] = Set(
    CodeDojo.CodeForces,
    CodeDojo.AtCoder,
    CodeDojo.LuoGu
  )

  val SupportedLanguages: Set[Language] = Set(
    Language.Python,
    Language.Java,
    Language.C,
    Language.Cpp,
    Language.GO
  )

  def isAcmDojo(codeDojo: CodeDojo): Boolean = SupportedDojos.contains(codeDojo)

  def isSupported(codeDojo: CodeDojo, language: Language): Boolean =
    configurationTypeIdFor(codeDojo, language).isDefined

  def configurationTypeIdFor(codeDojo: CodeDojo, language: Language): Option[String] =
    if !SupportedDojos.contains(codeDojo) then None
    else
      language match {
        case Language.Python           => Some(PythonConfigurationTypeId)
        case Language.Java             => Some(JavaScratchConfigurationTypeId)
        case Language.C | Language.Cpp => Some(CppFileConfigurationTypeId)
        case Language.GO               => Some(GoApplicationConfigurationTypeId)
        case _                         => None
      }

  def selectActiveTestCaseInput(
    testCases: List[ChallengeSettings.TestCase],
    defaultTestCases: List[ChallengeSettings.TestCase] = Nil
  ): String =
    testCases.headOption
      .orElse(defaultTestCases.headOption)
      .flatMap(tc => Option(tc.input))
      .getOrElse("")

  def planStdinFile(sourceFilePath: String, runConfigurationTitle: String): Path = {
    val sourcePath = Path.of(sourceFilePath).toAbsolutePath.normalize()
    val configName = effectiveConfigurationName(sourcePath, runConfigurationTitle)
    val parentDir  = Option(sourcePath.getParent).getOrElse(Path.of("").toAbsolutePath.normalize())
    parentDir.resolve(s"${configName}_test.txt")
  }

  def toScratchFileUrl(sourcePath: Path): String = {
    val uri = sourcePath.toAbsolutePath.normalize().toUri
    s"${uri.getScheme}:${uri.getSchemeSpecificPart}"
  }

  def plan(request: AcmLocalRunRequest): Option[AcmLocalRunPlan] =
    configurationTypeIdFor(request.codeDojo, request.language).map { configTypeId =>
      val sourcePath         = Path.of(request.sourceFilePath).toAbsolutePath.normalize()
      val configurationName  = effectiveConfigurationName(sourcePath, request.runConfigurationTitle)
      val stdinFilePath      = planStdinFile(request.sourceFilePath, configurationName)
      val stdinContent       = Option(request.stdinContent).getOrElse("")
      val sourceAbsolutePath = sourcePath.toString
      val stdinAbsolutePath  = stdinFilePath.toAbsolutePath.normalize().toString

      val properties = request.language match {
        case Language.Python =>
          List(
            RunConfigPropertySpec("setRedirectInput", RunConfigPropertyValue.BoolValue(true)),
            RunConfigPropertySpec("setScriptName", RunConfigPropertyValue.StringValue(sourceAbsolutePath)),
            RunConfigPropertySpec("setInputFile", RunConfigPropertyValue.StringValue(stdinAbsolutePath))
          )
        case Language.Java =>
          val mainClassName  = extractJavaMainClassName(request.sourceCode.getOrElse(""))
          val scratchFileUrl = toScratchFileUrl(sourcePath)
          List(
            RunConfigPropertySpec(
              "setRedirectInput",
              RunConfigPropertyValue.BoolValue(true),
              List("getInputRedirectOptions")
            ),
            RunConfigPropertySpec(
              "setRedirectInputPath",
              RunConfigPropertyValue.StringValue(stdinAbsolutePath),
              List("getInputRedirectOptions")
            ),
            RunConfigPropertySpec("setMainClassName", RunConfigPropertyValue.StringValue(mainClassName)),
            RunConfigPropertySpec("setScratchFileUrl", RunConfigPropertyValue.StringValue(scratchFileUrl))
          )
        case Language.C | Language.Cpp =>
          List(
            RunConfigPropertySpec("setRedirectInput", RunConfigPropertyValue.BoolValue(true)),
            RunConfigPropertySpec("setRedirectInputPath", RunConfigPropertyValue.StringValue(stdinAbsolutePath)),
            RunConfigPropertySpec("setSourceFile", RunConfigPropertyValue.StringValue(request.sourceFilePath), List("getOptions"))
          )
        case Language.GO =>
          List(
            RunConfigPropertySpec("setRedirectInput", RunConfigPropertyValue.BoolValue(true)),
            RunConfigPropertySpec("setRedirectInputPath", RunConfigPropertyValue.StringValue(stdinAbsolutePath)),
            RunConfigPropertySpec("setFilePathsString", RunConfigPropertyValue.StringValue(sourceAbsolutePath))
          )
        case _ =>
          Nil
      }

      AcmLocalRunPlan(
        configurationTypeId = configTypeId,
        configurationName = configurationName,
        stdinFilePath = stdinFilePath,
        stdinContent = stdinContent,
        properties = properties
      )
    }

  def extractJavaMainClassName(sourceCode: String): String = {
    if sourceCode == null || sourceCode.isEmpty then DefaultJavaMainClassName
    else {
      val tokens        = tokenizeTopLevelJava(sourceCode)
      val packageName   = extractPackageName(tokens)
      val mainClassName = extractTopLevelPublicClassName(tokens).getOrElse(DefaultJavaMainClassName)
      packageName match {
        case Some(pkg) if pkg.nonEmpty => s"$pkg.$mainClassName"
        case _                         => mainClassName
      }
    }
  }

  private def effectiveConfigurationName(sourcePath: Path, runConfigurationTitle: String): String = {
    val trimmed = Option(runConfigurationTitle).map(_.trim).getOrElse("")
    if trimmed.nonEmpty then trimmed
    else {
      val fileName = Option(sourcePath.getFileName).map(_.toString).getOrElse("solution")
      val dotIndex = fileName.lastIndexOf('.')
      if dotIndex > 0 then fileName.substring(0, dotIndex) else fileName
    }
  }

  private enum JavaToken {
    case Word(value: String)
    case Symbol(value: Char)
    case TopLevelBlock
  }

  private def tokenizeTopLevelJava(source: String): Vector[JavaToken] = {
    val builder    = Vector.newBuilder[JavaToken]
    val length     = source.length
    var i          = 0
    var braceDepth = 0
    var parenDepth = 0

    while i < length do {
      val c = source.charAt(i)
      if Character.isWhitespace(c) then i += 1
      else if c == '/' && i + 1 < length && source.charAt(i + 1) == '/' then {
        i += 2
        while i < length && source.charAt(i) != '\n' do i += 1
      } else if c == '/' && i + 1 < length && source.charAt(i + 1) == '*' then {
        i += 2
        while i + 1 < length && !(source.charAt(i) == '*' && source.charAt(i + 1) == '/') do i += 1
        i = math.min(length, i + 2)
      } else if c == '"' && i + 2 < length && source.charAt(i + 1) == '"' && source.charAt(i + 2) == '"' then {
        i += 3
        var closed = false
        while i < length && !closed do {
          if source.charAt(i) == '\\' && i + 1 < length then i += 2
          else if i + 2 < length &&
            source.charAt(i) == '"' &&
            source.charAt(i + 1) == '"' &&
            source.charAt(i + 2) == '"'
          then {
            i += 3
            closed = true
          } else i += 1
        }
      } else if c == '"' then {
        i += 1
        var closed = false
        while i < length && !closed do {
          val ch = source.charAt(i)
          if ch == '\\' && i + 1 < length then i += 2
          else if ch == '"' || ch == '\n' then {
            i += 1
            closed = true
          } else i += 1
        }
      } else if c == '\'' then {
        i += 1
        var closed = false
        while i < length && !closed do {
          val ch = source.charAt(i)
          if ch == '\\' && i + 1 < length then i += 2
          else if ch == '\'' || ch == '\n' then {
            i += 1
            closed = true
          } else i += 1
        }
      } else if c == '(' then {
        parenDepth += 1
        i += 1
      } else if c == ')' then {
        if parenDepth > 0 then parenDepth -= 1
        i += 1
      } else if c == '{' then {
        if parenDepth == 0 && braceDepth == 0 then builder += JavaToken.TopLevelBlock
        braceDepth += 1
        i += 1
      } else if c == '}' then {
        if braceDepth > 0 then braceDepth -= 1
        i += 1
      } else if braceDepth == 0 && parenDepth == 0 then {
        if Character.isJavaIdentifierStart(c) then {
          val start = i
          i += 1
          while i < length && Character.isJavaIdentifierPart(source.charAt(i)) do i += 1
          builder += JavaToken.Word(source.substring(start, i))
        } else {
          builder += JavaToken.Symbol(c)
          i += 1
        }
      } else {
        i += 1
      }
    }

    builder.result()
  }

  private def extractPackageName(tokens: Vector[JavaToken]): Option[String] = {
    val pkgIdx = tokens.indexOf(JavaToken.Word("package"))
    if pkgIdx < 0 then None
    else {
      val parts        = List.newBuilder[String]
      var i            = pkgIdx + 1
      var expectWord   = true
      var terminated   = false
      var malformed    = false
      while i < tokens.length && !terminated && !malformed do {
        tokens(i) match {
          case JavaToken.Word(part) if expectWord =>
            parts += part
            expectWord = false
          case JavaToken.Symbol('.') if !expectWord =>
            expectWord = true
          case JavaToken.Symbol(';') if !expectWord =>
            terminated = true
          case _ =>
            malformed = true
        }
        i += 1
      }
      val collected = parts.result()
      if terminated && collected.nonEmpty then Some(collected.mkString(".")) else None
    }
  }

  private def extractTopLevelPublicClassName(tokens: Vector[JavaToken]): Option[String] = {
    var sawPublic  = false
    var prevWasDot = false
    var i          = 0
    while i < tokens.length do {
      tokens(i) match {
        case JavaToken.Symbol(';') | JavaToken.TopLevelBlock =>
          sawPublic = false
          prevWasDot = false
        case JavaToken.Symbol('.') =>
          prevWasDot = true
        case JavaToken.Word("public") if !prevWasDot =>
          sawPublic = true
          prevWasDot = false
        case JavaToken.Word("class") if !prevWasDot =>
          if sawPublic && i + 1 < tokens.length then {
            tokens(i + 1) match {
              case JavaToken.Word(className) => return Some(className)
              case _                         => ()
            }
          }
          sawPublic = false
          prevWasDot = false
        case JavaToken.Word("interface" | "enum" | "record") if !prevWasDot =>
          sawPublic = false
          prevWasDot = false
        case _ =>
          prevWasDot = false
      }
      i += 1
    }
    None
  }
}
