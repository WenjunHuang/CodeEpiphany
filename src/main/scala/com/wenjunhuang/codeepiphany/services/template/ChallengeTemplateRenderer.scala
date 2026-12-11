package com.wenjunhuang.codeepiphany.services.template

import cats.syntax.all.*
import com.wenjunhuang.codeepiphany.model.{ CodeDojo, Constants, Language, LanguageVersion }
import org.apache.velocity.VelocityContext
import org.apache.velocity.app.VelocityEngine

import java.io.{ BufferedReader, File, StringReader, StringWriter }
import java.nio.charset.StandardCharsets
import java.nio.file.Path
import java.time.{ Clock, LocalDateTime }
import java.time.format.DateTimeFormatter
import scala.annotation.static
import scala.util.Using

enum TemplateKind(val directoryName: String, val genericDefaultPath: String, val lineSeparator: String) {
  case Code     extends TemplateKind("code", "/templates/code.ft", "\n")
  case FileName extends TemplateKind("filename", "/templates/filename.ft", "")
}

final case class RenderedFilePath(segments: List[String], fileExt: String) {
  def relativePath: String = relativePath(File.separator)

  def relativePath(separator: String): String =
    segments.mkString(start = "", sep = separator, end = s".$fileExt")

  def resolveIn(sourceFolder: File): File =
    new File(sourceFolder, relativePath(File.separator)).getAbsoluteFile

  def resolvePath(sourceFolder: Path): Path = {
    val parent = segments.init.foldLeft(sourceFolder)(_.resolve(_))
    parent.resolve(s"${segments.last}.$fileExt").toAbsolutePath.normalize()
  }
}

final case class RenderedChallenge(filePath: RenderedFilePath, code: String)

/** Public Velocity tool exposed as `$velocity` inside challenge templates. */
final class TemplateTools(clock: Clock) {
  def camelCaseName(str: String): String = ChallengeTemplateRenderer.camelCaseName(str)

  def smallCamelCaseName(str: String): String = ChallengeTemplateRenderer.smallCamelCaseName(str)

  def snakeCaseName(str: String): String = ChallengeTemplateRenderer.snakeCaseName(str)

  def slugify(str: String): String = ChallengeTemplateRenderer.slugify(str)

  def dateTime(): String =
    LocalDateTime.now(clock).format(ChallengeTemplateRenderer.DateTimeFormat)

  override def toString: String = ""
}

class ChallengeTemplateRenderer(
  clock: Clock = Clock.systemDefaultZone(),
  resourceLoader: String => Option[String] = ChallengeTemplateRenderer.loadClasspathResource
) {
  private val tools: TemplateTools = new TemplateTools(clock)

  def renderCode(
    template: String,
    language: Language,
    challenge: Any
  ): Either[Exception, String] =
    evaluateTemplate(Option(template).getOrElse(""), language, challenge)

  def renderFilePath(
    fileNameTemplate: String,
    language: Language,
    challenge: Any
  ): Either[Exception, RenderedFilePath] = {
    val rawSegments = Option(fileNameTemplate)
      .getOrElse("")
      .split("[\\\\/]")
      .toList
      .filterNot(_.trim.isEmpty)

    val renderedSegments =
      if rawSegments.isEmpty then Right(List(ChallengeTemplateRenderer.DefaultUnnamedFile))
      else
        rawSegments.traverse { segmentTemplate =>
          evaluateTemplate(segmentTemplate, language, challenge)
            .map(ChallengeTemplateRenderer.sanitizeFilename)
        }

    renderedSegments.map(RenderedFilePath(_, language.fileExt))
  }

  def renderChallenge(
    fileNameTemplate: String,
    codeTemplate: String,
    language: Language,
    challenge: Any
  ): Either[Exception, RenderedChallenge] =
    (
      renderFilePath(fileNameTemplate, language, challenge),
      renderCode(codeTemplate, language, challenge)
    ).mapN(RenderedChallenge.apply)

  def loadDefaultTemplate(
    kind: TemplateKind,
    codeDojo: CodeDojo,
    language: Language,
    languageVersion: LanguageVersion
  ): Either[Exception, String] = {
    val candidates = ChallengeTemplateRenderer.defaultTemplateCandidatePaths(kind, codeDojo, language, languageVersion)
    candidates.iterator
      .flatMap(resourceLoader)
      .nextOption()
      .map(ChallengeTemplateRenderer.normalizeTemplateLines(_, kind.lineSeparator))
      .toRight(
        new IllegalStateException(
          s"Default ${kind.directoryName} template not found for ${codeDojo.value} ${language.value} ${languageVersion.version}"
        )
      )
  }

  def loadDefaultCodeTemplate(
    codeDojo: CodeDojo,
    language: Language,
    languageVersion: LanguageVersion
  ): Either[Exception, String] =
    loadDefaultTemplate(TemplateKind.Code, codeDojo, language, languageVersion)

  def loadDefaultFileNameTemplate(
    codeDojo: CodeDojo,
    language: Language,
    languageVersion: LanguageVersion
  ): Either[Exception, String] =
    loadDefaultTemplate(TemplateKind.FileName, codeDojo, language, languageVersion)

  private def evaluateTemplate(
    template: String,
    language: Language,
    challenge: Any
  ): Either[Exception, String] = {
    val context = new VelocityContext()
    context.put("challenge", challenge)
    context.put("beginRegion", language.createComment(Constants.SUBMIT_CODE_REGION_BEGIN))
    context.put("endRegion", language.createComment(Constants.SUBMIT_CODE_REGION_END))
    context.put("velocity", tools)
    val writer = new StringWriter()
    try {
      val evaluated = ChallengeTemplateRenderer.velocityEngine.evaluate(context, writer, Constants.PROJECT_NAME, template)
      if evaluated then Right(writer.toString)
      else Left(new IllegalArgumentException("Failed to evaluate Velocity template"))
    } catch {
      case e: Exception => Left(e)
    } finally writer.close()
  }
}

object ChallengeTemplateRenderer {
  val DefaultUnnamedFile: String = "unnamed_file"

  private[template] val DateTimeFormat: DateTimeFormatter =
    DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")

  private val IllegalFilenameCharsRegex         = """[\\/:*?"<>|]"""
  private val ControlCharsRegex                 = "\\p{Cntrl}"
  private val LeadingTrailingDotsAndSpacesRegex = "^[\\s.]+|[\\s.]+$"

  private lazy val velocityEngine: VelocityEngine = {
    val engine = new VelocityEngine()
    engine.init()
    engine
  }

  private val defaultInstance: ChallengeTemplateRenderer =
    new ChallengeTemplateRenderer(Clock.systemDefaultZone(), loadClasspathResource)

  @static
  def defaultRenderer(): ChallengeTemplateRenderer = defaultInstance

  def defaultTemplateCandidatePaths(
    kind: TemplateKind,
    codeDojo: CodeDojo,
    language: Language,
    languageVersion: LanguageVersion
  ): List[String] = {
    val baseDir       = s"/templates/${codeDojo.value}/${kind.directoryName}"
    val version       = Option(languageVersion).map(_.version).getOrElse("")
    val versionedPath = Option.when(version.nonEmpty)(s"$baseDir/${language.fileExt}$version.ft")
    val languagePath  = s"$baseDir/${language.fileExt}.ft"
    versionedPath.toList :+ languagePath :+ kind.genericDefaultPath
  }

  def loadClasspathResource(path: String): Option[String] =
    Option(getClass.getResourceAsStream(path)).map { stream =>
      Using.resource(stream) { input =>
        new String(input.readAllBytes(), StandardCharsets.UTF_8)
      }
    }

  private[template] def normalizeTemplateLines(rawContent: String, lineSeparator: String): String =
    Using.resource(new BufferedReader(new StringReader(rawContent))) { reader =>
      Iterator.continually(reader.readLine()).takeWhile(_ != null).mkString(lineSeparator)
    }

  def sanitizeFilename(input: String): String = {
    if input == null || input.isEmpty then DefaultUnnamedFile
    else {
      val cleaned = input
        .replaceAll(IllegalFilenameCharsRegex, "")
        .replaceAll(ControlCharsRegex, "")
        .replaceAll(LeadingTrailingDotsAndSpacesRegex, "")
      if cleaned.isEmpty then DefaultUnnamedFile else cleaned
    }
  }

  def camelCaseName(str: String): String = str match
    case null => ""
    case _    => str.split("[\\s_-]").map(_.capitalize).mkString("")

  def smallCamelCaseName(str: String): String = str match
    case null => ""
    case _ =>
      camelCaseName(str) match
        case "" => ""
        case s  => s"${s.head.toLower}${s.tail}"

  def snakeCaseName(str: String): String = str match
    case null => ""
    case _    => str.split("(?=[A-Z])").flatMap(_.split("[\\s_-]")).map(_.toLowerCase).mkString("_")

  def slugify(str: String): String = str match
    case null => ""
    case _    => str.split("[\\s_-]").map(_.toLowerCase).mkString("-")
}
