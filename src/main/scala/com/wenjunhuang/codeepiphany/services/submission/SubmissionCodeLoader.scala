package com.wenjunhuang.codeepiphany.services.submission

import cats.effect.IO
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.{ VfsUtilCore, VirtualFile }
import com.wenjunhuang.codeepiphany.model.{ CodeDojo, Language }
import com.wenjunhuang.codeepiphany.settings.ChallengeSettings
import com.wenjunhuang.codeepiphany.settings.ChallengeSettings.ChallengeSettingsStateItem

final case class LoadedChallengeCode(
  item: ChallengeSettingsStateItem,
  localCode: String,
  processedCode: String
)

object SubmissionCodeLoader {

  def extractCode(codeDojo: CodeDojo, language: Language, localCode: String): String =
    if codeDojo.requiresCodeRegionEnclosure then language.extractCodeFromRegion(localCode)
    else localCode

  def loadAndExtract(
    codeDojo: CodeDojo,
    language: Language,
    readLocalCode: IO[String]
  ): IO[(String, String)] =
    readLocalCode.flatMap { localCode =>
      IO.delay((localCode, extractCode(codeDojo, language, localCode)))
    }

  def findSettingItem(
    project: Project,
    expectedDojo: CodeDojo,
    vf: VirtualFile
  ): IO[ChallengeSettingsStateItem] =
    IO.delay {
      val settings = ChallengeSettings.getInstance(project)
      settings.findChallengeId(vf) match
        case Some(item) if item.dojo == expectedDojo => item
        case _ => throw new IllegalAccessException(s"Cannot find setting for ${vf.getName}")
    }

  def readVirtualFile(vf: VirtualFile): IO[String] =
    IO.blocking(VfsUtilCore.loadText(vf))

  def loadFromVirtualFile(
    project: Project,
    expectedDojo: CodeDojo,
    vf: VirtualFile
  ): IO[LoadedChallengeCode] =
    for {
      item                       <- findSettingItem(project, expectedDojo, vf)
      (localCode, processedCode) <- loadAndExtract(expectedDojo, item.language, readVirtualFile(vf))
    } yield LoadedChallengeCode(item, localCode, processedCode)
}
