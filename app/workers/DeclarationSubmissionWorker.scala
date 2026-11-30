/*
 * Copyright 2026 HM Revenue & Customs
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package workers

import connectors.{HODConnector, HipConnector}
import models.{CMASubmissionResponse, ChargeReference, HipSubmissionResponse, Response, SubmissionResponse}
import models.declarations.{Declaration, State}
import org.apache.pekko.stream.scaladsl.{Keep, Sink, SinkQueueWithCancel, Source}
import org.apache.pekko.stream.{ActorAttributes, Materializer}
import play.api.{Configuration, Logger}
import repositories.{DeclarationsRepository, LockRepository}
import uk.gov.hmrc.play.audit.http.connector.AuditConnector
import util.AuditingTools

import javax.inject.{Inject, Singleton}
import scala.concurrent.duration.*
import scala.concurrent.{ExecutionContext, Future}
import scala.util.control.NonFatal

@Singleton
class DeclarationSubmissionWorker @Inject() (
  declarationsRepository: DeclarationsRepository,
  override protected val lockRepository: LockRepository,
  hodConnector: HODConnector,
  hipConnector: HipConnector,
  config: Configuration,
  auditConnector: AuditConnector,
  auditingTools: AuditingTools
)(implicit mat: Materializer, ec: ExecutionContext)
    extends BaseDeclarationWorker {

  private val logger = Logger(this.getClass)

  private val isUsingHip: Boolean = config.get[Boolean]("feature.isUsingHip")

  private def submit(declaration: Declaration, isAmendment: Boolean): Future[Response] =
    if (isUsingHip) hipConnector.submit(declaration, isAmendment) else hodConnector.submit(declaration, isAmendment)

  private val initialDelay: FiniteDuration =
    durationValueFromConfig("workers.declaration-submission-worker.initial-delay", config)
  private val interval: FiniteDuration     =
    durationValueFromConfig("workers.declaration-submission-worker.interval", config)
  private val per: FiniteDuration          =
    durationValueFromConfig("workers.declaration-submission-worker.throttle.per", config)
  private val parallelism: Int             = config.get[Int]("workers.declaration-submission-worker.parallelism")
  private val elements: Int                = config.get[Int]("workers.declaration-submission-worker.throttle.elements")

  private val delivered = Map(
    ChargeReference(23618) -> "8c01fdb0-13f7-42e6-a6b0-3e4d1b5b4698",
    ChargeReference(23867) -> "afd4ffeb-5180-4d04-9013-45da04d89682"
  )

  private def staleLockTimestamp(d: Declaration): Option[String] =
    (d.chargeReference.value, d.correlationId) match {
      case (8615, "0891147e-31d7-40c0-9f9e-43fe60ac7208") => Some("2023-11-02T15:55:24.065945")
      case (8616, "79c0f229-e5a7-4fa5-9992-8800c41293e7") => Some("2023-11-02T15:55:24.911297")
      case _                                              => None
    }

  private def markDelivered(): Future[Unit] =
    Future
      .traverse(delivered.toList) { case (ref, correlationId) =>
        declarationsRepository
          .markOutstandingAsSent(ref, correlationId)
          .map { count =>
            if (count > 0) logger.info(s"Marked $ref as sent to ETMP")
          }
          .recover { case NonFatal(error) =>
            logger.warn(s"Could not mark $ref as sent. Will retry on the next poll.", error)
          }
      }
      .map(_ => ())

  private def lockForSubmission(d: Declaration): Future[(Boolean, Declaration)] =
    staleLockTimestamp(d) match {
      case Some(timestamp) =>
        lockRepository.removeMatchingLegacyLock(d.chargeReference.value, timestamp).flatMap { removed =>
          if (removed) logger.info(s"Removed stale ETMP lock for ${d.chargeReference}")
          getLock(d)
        }
      case _               => getLock(d)
    }

  private def checkRedelivery(d: Declaration): Future[List[Declaration]] =
    if (staleLockTimestamp(d).isEmpty) Future.successful(List(d))
    else {
      // Another ECS task may have sent this declaration between selection and lock acquisition.
      declarationsRepository
        .get(d.chargeReference)
        .recover { case NonFatal(error) =>
          logger.warn(s"Could not check redelivery status for ${d.chargeReference}", error)
          None
        }
        .flatMap {
          case Some(current)
              if current.correlationId == d.correlationId && current.state == State.Paid && !current.sentToEtmp =>
            Future.successful(List(current))
          case _ => lockRepository.release(d.chargeReference.value).map(_ => Nil)
        }
    }

  val tap: SinkQueueWithCancel[(Declaration, Response)] = {

    logger.info("Declaration submission worker started")

    Source
      .tick(initialDelay, interval, ())
      .mapAsync(1)(_ => markDelivered())
      .flatMapConcat(_ => declarationsRepository.paidDeclarationsForEtmp)
      .filterNot(d => delivered.get(d.chargeReference).contains(d.correlationId))
      .throttle(elements, per)
      .mapAsync(parallelism)(lockForSubmission)
      .mapConcat { lockResult =>
        val (lockAcquired, declaration) = lockResult

        logger.info(
          s"[DeclarationSubmissionWorker] Paid declaration selected for ETMP. " +
            s"ChargeReference: ${declaration.chargeReference}, " +
            s"CorrelationId: ${declaration.correlationId}, " +
            s"LockAcquired: $lockAcquired"
        )

        lockSuccessful(lockResult)
      }
      .mapAsync(parallelism)(checkRedelivery)
      .mapConcat(identity)
      .mapAsync(parallelism) { declaration =>
        for {
          result <- submit(declaration, isAmendment = false)
          _      <- result match {
                      case SubmissionResponse.Submitted | CMASubmissionResponse.Submitted |
                          HipSubmissionResponse.Submitted =>
                        auditConnector.sendExtendedEvent(
                          auditingTools.buildDeclarationSubmittedDataEvent(declaration.data, declaration.journeyData)
                        )
                        declarationsRepository.setSentToEtmp(declaration.chargeReference, sentToEtmp = true)
                      case SubmissionResponse.Error | CMASubmissionResponse.Error | HipSubmissionResponse.Error    =>
                        logger.error(
                          s"""PNGRS_DES_SUBMISSION_FAILURE call to DES (EIS) is failed.
                   |ChargeReference:  ${declaration.chargeReference},
                   |CorrelationId:  ${declaration.correlationId}""".stripMargin.replace("\n", " ")
                        )
                        Future.successful(())
                      case SubmissionResponse.ParsingException | CMASubmissionResponse.ParsingException |
                          HipSubmissionResponse.ParsingException =>
                        Future.successful(())
                      case SubmissionResponse.Failed | CMASubmissionResponse.Failed | HipSubmissionResponse.Failed =>
                        logger.error(
                          s"""PNGRS_DES_SUBMISSION_FAILURE BAD Request is received from DES (EIS).
                   |ChargeReference:  ${declaration.chargeReference},
                   |CorrelationId:  ${declaration.correlationId}""".stripMargin.replace("\n", " ")
                        )
                        declarationsRepository.setState(declaration.chargeReference, State.SubmissionFailed)
                    }
        } yield (declaration, result)
      }
      .mapAsync(parallelism) { response =>
        lockRepository.release(response._1.chargeReference.value)
        Future.successful(response)
      }
      .via(logIfStopped)
      .wireTapMat(Sink.queue())(Keep.right)
      .toMat(Sink.ignore)(Keep.left)
      .withAttributes(ActorAttributes.supervisionStrategy(supervisionStrategy))
      .run()
  }
}
