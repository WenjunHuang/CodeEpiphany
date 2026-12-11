package com.wenjunhuang.codeepiphany.services.runner

import cats.effect.IO
import com.intellij.execution.configurations.{ ConfigurationFactory, ConfigurationTypeUtil, RunConfiguration }
import com.intellij.execution.executors.DefaultRunExecutor
import com.intellij.execution.{ ExecutorRegistry, ProgramRunnerUtil, RunManager }
import com.intellij.openapi.application.{ ApplicationManager, ModalityState }
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.io.FileUtil
import com.intellij.openapi.vfs.LocalFileSystem

class IntelliJAcmRunConfigLauncher(
  private val project: Project,
  private val modalityStateProvider: () => ModalityState = () => ModalityState.defaultModalityState()
) extends AcmRunConfigurationLauncher {

  override def isConfigurationTypeAvailable(configurationTypeId: String): Boolean =
    Option(ConfigurationTypeUtil.findConfigurationType(configurationTypeId))
      .exists(_.getConfigurationFactories.nonEmpty)

  override def launch(plan: AcmLocalRunPlan): IO[Unit] = {
    val modalityState = modalityStateProvider()
    for {
      configType <- IO
        .delay(Option(ConfigurationTypeUtil.findConfigurationType(plan.configurationTypeId)))
        .flatMap {
          case Some(ct) if ct.getConfigurationFactories.nonEmpty => IO.pure(ct)
          case _ =>
            IO.raiseError(
              new IllegalStateException(
                s"Run configuration type '${plan.configurationTypeId}' is not available in this IDE."
              )
            )
        }
      stdinFile <- IO.blocking {
        val file = plan.stdinFilePath.toFile
        FileUtil.writeToFile(file, plan.stdinContent)
        file
      }
      _ <- IO.async_[Unit] { cb =>
        ApplicationManager.getApplication.invokeLater(
          new Runnable {
            override def run(): Unit = {
              try {
                LocalFileSystem.getInstance().refreshAndFindFileByIoFile(stdinFile)
                val factory   = configType.getConfigurationFactories.head
                val runConfig = factory.createTemplateConfiguration(project)
                runConfig.setName(plan.configurationName)
                IntelliJAcmRunConfigLauncher.applyProperties(runConfig, plan.properties)
                executeRunConfiguration(runConfig, factory)
                cb(Right(()))
              } catch {
                case e: Throwable => cb(Left(e))
              }
            }
          },
          modalityState
        )
      }
    } yield ()
  }

  private def executeRunConfiguration(runConfig: RunConfiguration, factory: ConfigurationFactory): Unit = {
    val runManager       = RunManager.getInstance(project)
    val runnerAndSetting = runManager.createConfiguration(runConfig, factory)
    runManager.addConfiguration(runnerAndSetting)
    runManager.setSelectedConfiguration(runnerAndSetting)

    val executor = Option(ExecutorRegistry.getInstance().getExecutorById(DefaultRunExecutor.EXECUTOR_ID))
      .getOrElse(throw new IllegalStateException("Default run executor is not available."))
    ProgramRunnerUtil.executeConfiguration(runnerAndSetting, executor)
  }
}

object IntelliJAcmRunConfigLauncher {
  def runnerFor(
    project: Project,
    modalityStateProvider: () => ModalityState = () => ModalityState.defaultModalityState()
  ): AcmLocalTestRunner =
    new AcmLocalTestRunner(new IntelliJAcmRunConfigLauncher(project, modalityStateProvider))

  private[runner] def applyProperties(
    target: AnyRef,
    properties: List[RunConfigPropertySpec]
  ): Unit = {
    properties.foreach { prop =>
      val receiver = prop.targetGetterPath.foldLeft(target) { (current, getterName) =>
        val next = current.getClass.getMethod(getterName).invoke(current)
        if next == null then
          throw new IllegalStateException(
            s"Getter '$getterName' returned null on ${current.getClass.getName}"
          )
        next
      }
      prop.value match {
        case RunConfigPropertyValue.BoolValue(v) =>
          receiver.getClass
            .getMethod(prop.setterName, classOf[Boolean])
            .invoke(receiver, java.lang.Boolean.valueOf(v))
        case RunConfigPropertyValue.StringValue(v) =>
          receiver.getClass
            .getMethod(prop.setterName, classOf[String])
            .invoke(receiver, v)
      }
    }
  }
}
