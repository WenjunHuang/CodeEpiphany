package com.wenjunhuang.codeepiphany.services

import cats.effect.IO
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import com.wenjunhuang.codeepiphany.model.{ CodeDojo, SubmissionResult }
import com.wenjunhuang.codeepiphany.services.submission.SubmissionCodeLoader
import com.wenjunhuang.codeepiphany.settings.ChallengeSettings.{ ChallengeSettingsStateItem, TestCase }
import fs2.Stream

abstract class BaseCodeEvaluationService(protected val myProject: Project, protected val myCodeDojo: CodeDojo) {
  type EvaluationRequest
  type EvaluationResponse
  protected case class EvaluationResponseInfo(result: SubmissionResult, message: String)

  def evaluateCode(vf: VirtualFile, customTestCases: Option[List[TestCase]]): IO[Unit] =
    SubmissionCodeLoader.loadFromVirtualFile(myProject, myCodeDojo, vf).flatMap { loaded =>
      evaluateLoadedCode(loaded.item, loaded.processedCode, customTestCases)
    }

  def evaluateCode(
    item: ChallengeSettingsStateItem,
    readLocalCode: IO[String],
    customTestCases: Option[List[TestCase]]
  ): IO[Unit] =
    for {
      _ <-
        if item.dojo == myCodeDojo then IO.unit
        else
          IO.raiseError(
            new IllegalAccessException(s"Challenge setting dojo ${item.dojo} does not match $myCodeDojo")
          )
      (_, processedCode) <- SubmissionCodeLoader.loadAndExtract(myCodeDojo, item.language, readLocalCode)
      _                  <- evaluateLoadedCode(item, processedCode, customTestCases)
    } yield ()

  protected def prepareRequest(
    item: ChallengeSettingsStateItem,
    customTestCases: Option[List[TestCase]]
  ): IO[EvaluationRequest]

  protected def callApi(
    request: EvaluationRequest,
    code: String,
    customTestCases: Option[List[TestCase]]
  ): Stream[IO, EvaluationResponse]

  protected def handleEvaluationResponse(
    response: EvaluationResponse,
    request: EvaluationRequest,
    code: String,
    customTestCases: Option[List[TestCase]]
  ): IO[EvaluationResponseInfo]

  protected def reportEvaluationResult(
    lastResponseInfo: EvaluationResponseInfo,
    lastResponse: EvaluationResponse
  ): IO[Unit]

  private def evaluateLoadedCode(
    item: ChallengeSettingsStateItem,
    processedCode: String,
    customTestCases: Option[List[TestCase]]
  ): IO[Unit] =
    for {
      request <- prepareRequest(item, customTestCases)
      _       <- executeEvaluation(request, processedCode, customTestCases)
    } yield ()

  private def executeEvaluation(
    request: EvaluationRequest,
    code: String,
    customTestCases: Option[List[TestCase]]
  ): IO[Unit] = {
    callApi(request, code, customTestCases).evalMap { response =>
      handleEvaluationResponse(response, request, code, customTestCases).map((_, response))
    }.compile.last.flatMap {
      case Some((lastResponseInfo, lastResponse)) => reportEvaluationResult(lastResponseInfo, lastResponse)
      case None                                   => IO.unit
    }
  }
}
