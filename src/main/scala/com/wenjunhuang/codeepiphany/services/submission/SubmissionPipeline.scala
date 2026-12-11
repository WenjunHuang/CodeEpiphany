package com.wenjunhuang.codeepiphany.services.submission

import cats.effect.{ IO, Resource }
import cats.syntax.all.*
import com.wenjunhuang.codeepiphany.PluginBundle
import com.wenjunhuang.codeepiphany.database.Tables.SOLUTION_SUBMISSION
import com.wenjunhuang.codeepiphany.model.{ CodeDojo, SubmissionResult }
import com.wenjunhuang.codeepiphany.model.newtypes.SubmissionId
import com.wenjunhuang.codeepiphany.services.WebPreviewRequest
import com.wenjunhuang.codeepiphany.settings.ChallengeSettings.ChallengeSettingsStateItem
import com.wenjunhuang.codeepiphany.utils.IdGenerator
import fs2.Stream
import org.jooq.DSLContext
import org.jooq.impl.DSL

import java.time.LocalDateTime
import scala.jdk.OptionConverters.*

final case class SubmissionUpdate(
  result: SubmissionResult,
  message: String,
  dojoSubmissionId: String
)

final case class SubmissionExecutionResult(
  submissionId: SubmissionId,
  localCode: String,
  processedCode: String,
  finalUpdate: Option[SubmissionUpdate]
)

trait SubmissionAdapter {
  type Request
  type Response

  def codeDojo: CodeDojo

  def prepareRequest(dsl: DSLContext, item: ChallengeSettingsStateItem): Request

  def submit(
    request: Request,
    processedCode: String,
    ui: SubmissionUiPort
  ): Stream[IO, Response]

  def persistResponse(
    dsl: DSLContext,
    submissionId: SubmissionId,
    response: Response
  ): SubmissionUpdate

  def submissionDetailUrl(request: Request, dojoSubmissionId: String): Option[String]
}

final class SubmissionPipeline(
  dslContextResource: Resource[IO, DSLContext],
  uiPort: SubmissionUiPort,
  now: () => LocalDateTime = () => LocalDateTime.now()
) {

  def submit(
    adapter: SubmissionAdapter,
    item: ChallengeSettingsStateItem,
    readLocalCode: IO[String]
  ): IO[SubmissionExecutionResult] = {
    for {
      _ <-
        if item.dojo == adapter.codeDojo then IO.unit
        else
          IO.raiseError(
            new IllegalAccessException(
              s"Challenge setting dojo ${item.dojo} does not match ${adapter.codeDojo}"
            )
          )
      (localCode, processedCode) <- SubmissionCodeLoader.loadAndExtract(
        adapter.codeDojo,
        item.language,
        readLocalCode
      )
      request      <- dslContextResource.use(dsl => IO.delay(adapter.prepareRequest(dsl, item)))
      submissionId <- createSubmission(item, localCode, processedCode)
      finalUpdate <- executeSubmission(adapter, request, submissionId, processedCode)
        .onCancel(markSubmissionUnknown(submissionId, "Submission cancelled"))
        .handleErrorWith { error =>
          markSubmissionUnknown(submissionId, failureMessage(error)) *> IO.raiseError(error)
        }
      _ <- finalUpdate.traverse_ { update =>
        uiPort.reportSubmissionResult(buildConsoleMessage(adapter, request, update))
      }
    } yield SubmissionExecutionResult(
      submissionId = submissionId,
      localCode = localCode,
      processedCode = processedCode,
      finalUpdate = finalUpdate
    )
  }

  private def executeSubmission(
    adapter: SubmissionAdapter,
    request: adapter.Request,
    submissionId: SubmissionId,
    processedCode: String
  ): IO[Option[SubmissionUpdate]] =
    adapter
      .submit(request, processedCode, uiPort)
      .evalMap(response => updateSubmissionRecord(adapter, submissionId, response))
      .compile
      .last

  private def createSubmission(
    item: ChallengeSettingsStateItem,
    localCode: String,
    processedCode: String
  ): IO[SubmissionId] =
    dslContextResource.use { client =>
      IO.delay {
        client.transactionResult { trx =>
          val dsl = DSL.using(trx)
          val record = dsl
            .newRecord(SOLUTION_SUBMISSION)
            .setId(IdGenerator.nextId())
            .setChallengelanguageid(item.challengeLanguageId)
            .setLocalcode(localCode)
            .setSubmitcode(processedCode)
            .setSubmitdatetime(now())
            .setSolutionid(item.solutionId)
            .setResult(SubmissionResult.Processing.value)
          record.store()
          SubmissionId(record.getId)
        }
      }
    }

  private def updateSubmissionRecord(
    adapter: SubmissionAdapter,
    submissionId: SubmissionId,
    response: adapter.Response
  ): IO[SubmissionUpdate] =
    dslContextResource.use { client =>
      IO.delay {
        client.transactionResult { trx =>
          val dsl    = DSL.using(trx)
          val update = adapter.persistResponse(dsl, submissionId, response)
          dsl
            .selectFrom(SOLUTION_SUBMISSION)
            .where(SOLUTION_SUBMISSION.ID.eq(submissionId.value))
            .fetchOptional()
            .toScala
            .map { record =>
              record.setResult(update.result.value)
              record.setMessage(update.message)
              record.setDojosubmissionid(update.dojoSubmissionId)
              record.store()
              update
            }
            .getOrElse(throw new IllegalAccessException(s"Cannot find submission record for $submissionId"))
        }
      }
    }

  private def markSubmissionUnknown(submissionId: SubmissionId, message: String): IO[Unit] =
    dslContextResource.use { client =>
      IO.delay {
        client.transaction { trx =>
          val dsl = DSL.using(trx)
          dsl
            .update(SOLUTION_SUBMISSION)
            .set(SOLUTION_SUBMISSION.RESULT, SubmissionResult.Unknown.value)
            .set(SOLUTION_SUBMISSION.MESSAGE, message)
            .where(SOLUTION_SUBMISSION.ID.eq(submissionId.value))
            .execute()
          ()
        }
      }
    }

  private def buildConsoleMessage(
    adapter: SubmissionAdapter,
    request: adapter.Request,
    lastUpdate: SubmissionUpdate
  ): SubmissionConsoleMessage = {
    val detailPreview = adapter
      .submissionDetailUrl(request, lastUpdate.dojoSubmissionId)
      .map(url => WebPreviewRequest(url = url, host = adapter.codeDojo.domain, title = lastUpdate.dojoSubmissionId))

    val detailLinkLabel = detailPreview.map(_ => PluginBundle.message("submissionResult.viewDetails"))

    val normalizedMessage = Option(lastUpdate.message).getOrElse("")
    lastUpdate.result match {
      case SubmissionResult.Success =>
        val passedHeader = PluginBundle.message("submission.passed")
        val text =
          if normalizedMessage.nonEmpty then s"$passedHeader\n$normalizedMessage"
          else passedHeader
        SubmissionConsoleMessage(
          level = ConsoleReportLevel.Info,
          dojo = adapter.codeDojo,
          text = text,
          detailLinkLabel = detailLinkLabel,
          detailPreview = detailPreview
        )
      case other =>
        val verdictHeader = other.show
        val text =
          if normalizedMessage.nonEmpty then s"$verdictHeader\n$normalizedMessage"
          else verdictHeader
        SubmissionConsoleMessage(
          level = ConsoleReportLevel.Error,
          dojo = adapter.codeDojo,
          text = text,
          detailLinkLabel = detailLinkLabel,
          detailPreview = detailPreview
        )
    }
  }

  private def failureMessage(error: Throwable): String =
    Option(error.getMessage).filter(_.nonEmpty).getOrElse(error.getClass.getSimpleName)
}
