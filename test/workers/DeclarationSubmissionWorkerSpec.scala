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
import helpers.Constants
import models.{ChargeReference, HipSubmissionResponse, SubmissionResponse}
import models.declarations.{Declaration, State}
import org.apache.pekko.stream.Materializer
import org.apache.pekko.stream.scaladsl.Source
import org.mockito.Mockito
import org.mockito.Mockito.{reset, when}
import org.scalatest.BeforeAndAfterEach
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec
import org.scalatestplus.play.guice.GuiceOneAppPerSuite
import play.api.Configuration
import play.api.test.Helpers.{await, defaultAwaitTimeout}
import repositories.{DefaultDeclarationsRepository, DefaultLockRepository}
import uk.gov.hmrc.play.audit.http.connector.AuditConnector
import util.AuditingTools

import scala.concurrent.ExecutionContext.Implicits.global
import scala.concurrent.Future
import scala.util.control.ControlThrowable

class DeclarationSubmissionWorkerSpec
    extends AnyWordSpec
    with Matchers
    with GuiceOneAppPerSuite
    with BeforeAndAfterEach
    with Constants {

  val mockDeclarationsRepository: DefaultDeclarationsRepository = Mockito.mock(classOf[DefaultDeclarationsRepository])
  val mockLockRepository: DefaultLockRepository                 = Mockito.mock(classOf[DefaultLockRepository])
  val mockHodConnector: HODConnector                            = Mockito.mock(classOf[HODConnector])
  val mockHipConnector: HipConnector                            = Mockito.mock(classOf[HipConnector])
  val mockAuditConnector: AuditConnector                        = Mockito.mock(classOf[AuditConnector])
  val mockAuditingTools: AuditingTools                          = Mockito.mock(classOf[AuditingTools])

  private def configWithHip(isUsingHip: Boolean): Configuration =
    Configuration(
      app.injector
        .instanceOf[Configuration]
        .underlying
        .withValue(
          "feature.isUsingHip",
          com.typesafe.config.ConfigValueFactory.fromAnyRef(isUsingHip)
        )
    )

  val config: Configuration = configWithHip(isUsingHip = false)

  implicit val materializer: Materializer = app.injector.instanceOf[Materializer]

  trait Setup {
    def workerConfig: Configuration      = config
    lazy val declarationSubmissionWorker = new DeclarationSubmissionWorker(
      declarationsRepository = mockDeclarationsRepository,
      lockRepository = mockLockRepository,
      hodConnector = mockHodConnector,
      hipConnector = mockHipConnector,
      config = workerConfig,
      auditConnector = mockAuditConnector,
      auditingTools = mockAuditingTools
    )
  }

  trait HipSetup {
    lazy val declarationSubmissionWorker = new DeclarationSubmissionWorker(
      declarationsRepository = mockDeclarationsRepository,
      lockRepository = mockLockRepository,
      hodConnector = mockHodConnector,
      hipConnector = mockHipConnector,
      config = configWithHip(isUsingHip = true),
      auditConnector = mockAuditConnector,
      auditingTools = mockAuditingTools
    )
  }

  override def beforeEach(): Unit = {
    reset(mockDeclarationsRepository)
    when(
      mockDeclarationsRepository.markOutstandingAsSent(
        org.mockito.ArgumentMatchers.any[ChargeReference](),
        org.mockito.ArgumentMatchers.anyString()
      )
    )
      .thenReturn(Future.successful(0L))
    reset(mockLockRepository)
    reset(mockHodConnector)
    reset(mockHipConnector)
  }

  "DeclarationSubmissionWorker" when {
    ".tap" must {
      "skip delivered references while reconciliation fails and still submit eligible declarations" in new Setup {
        val delivered             = declaration.copy(
          correlationId = "8c01fdb0-13f7-42e6-a6b0-3e4d1b5b4698",
          chargeReference = ChargeReference(23618)
        )
        val otherDelivered        = declaration.copy(
          correlationId = "afd4ffeb-5180-4d04-9013-45da04d89682",
          chargeReference = ChargeReference(23867)
        )
        val retry                 = declaration.copy(
          correlationId = "0891147e-31d7-40c0-9f9e-43fe60ac7208",
          chargeReference = ChargeReference(8615),
          state = State.Paid
        )
        val staleSelection        = declaration.copy(
          correlationId = "79c0f229-e5a7-4fa5-9992-8800c41293e7",
          chargeReference = ChargeReference(8616),
          state = State.Paid
        )
        val ordinary              = declaration.copy(chargeReference = ChargeReference(105), state = State.Paid)
        override def workerConfig = config ++ Configuration(
          "workers.declaration-submission-worker.throttle.per" -> "10 milliseconds"
        )
        when(mockDeclarationsRepository.paidDeclarationsForEtmp).thenReturn(
          Source(List(delivered, otherDelivered, retry, staleSelection, ordinary))
        )
        when(mockDeclarationsRepository.markOutstandingAsSent(delivered.chargeReference, delivered.correlationId))
          .thenReturn(Future.failed(new RuntimeException("write failed")))
        when(mockLockRepository.removeMatchingLegacyLock(8615, "2023-11-02T15:55:24.065945"))
          .thenReturn(Future.successful(true))
        when(mockLockRepository.removeMatchingLegacyLock(8616, "2023-11-02T15:55:24.911297"))
          .thenReturn(Future.successful(false))
        for (d <- List(retry, staleSelection, ordinary)) {
          when(mockLockRepository.lock(d.chargeReference.value)).thenReturn(Future.successful(true))
          when(mockLockRepository.release(d.chargeReference.value)).thenReturn(Future.unit)
        }
        when(mockDeclarationsRepository.get(retry.chargeReference)).thenReturn(Future.successful(Some(retry)))
        when(mockDeclarationsRepository.get(staleSelection.chargeReference))
          .thenReturn(Future.successful(Some(staleSelection.copy(sentToEtmp = true))))
        for (d <- List(retry, ordinary)) {
          when(mockHodConnector.submit(d, isAmendment = false))
            .thenReturn(Future.successful(SubmissionResponse.Submitted))
          when(mockDeclarationsRepository.setSentToEtmp(d.chargeReference, sentToEtmp = true))
            .thenReturn(Future.successful(d))
        }

        await(declarationSubmissionWorker.tap.pull()) shouldBe Some(retry -> SubmissionResponse.Submitted)
        await(declarationSubmissionWorker.tap.pull()) shouldBe Some(ordinary -> SubmissionResponse.Submitted)
        for (d <- List(delivered, otherDelivered, staleSelection))
          Mockito.verify(mockHodConnector, Mockito.never()).submit(d, isAmendment = false)
        Mockito.verify(mockLockRepository).release(staleSelection.chargeReference.value)
      }

      "submit a queue of paid declarations to Etmp and returns a declaration with Submitted response" in new Setup {

        val queuedDeclaration: Declaration = declaration.copy(randomChargeReference())

        when(mockDeclarationsRepository.paidDeclarationsForEtmp).thenReturn(
          Source(Vector(declaration, queuedDeclaration))
        )

        when(mockLockRepository.lock(declaration.chargeReference.value)).thenReturn(Future.successful(true))
        when(mockHodConnector.submit(declaration, isAmendment = false))
          .thenReturn(Future.successful(SubmissionResponse.Submitted))
        when(mockDeclarationsRepository.setSentToEtmp(declaration.chargeReference, sentToEtmp = true))
          .thenReturn(Future.successful(declaration))
        when(mockLockRepository.release(declaration.chargeReference.value)).thenReturn(Future.unit)

        await(declarationSubmissionWorker.tap.pull()) shouldBe Some((declaration, SubmissionResponse.Submitted))

        when(mockLockRepository.lock(queuedDeclaration.chargeReference.value)).thenReturn(Future.successful(true))
        when(mockHodConnector.submit(queuedDeclaration, isAmendment = false))
          .thenReturn(Future.successful(SubmissionResponse.Submitted))
        when(mockDeclarationsRepository.setSentToEtmp(queuedDeclaration.chargeReference, sentToEtmp = true))
          .thenReturn(Future.successful(queuedDeclaration))
        when(mockLockRepository.release(queuedDeclaration.chargeReference.value)).thenReturn(Future.unit)

        await(declarationSubmissionWorker.tap.pull()) shouldBe Some((queuedDeclaration, SubmissionResponse.Submitted))

      }

      "return a declaration with an Error response when DES does not respond" in new Setup {

        when(mockDeclarationsRepository.paidDeclarationsForEtmp).thenReturn(Source(Vector(declaration)))

        when(mockLockRepository.lock(declaration.chargeReference.value)).thenReturn(Future.successful(true))
        when(mockHodConnector.submit(declaration, isAmendment = false))
          .thenReturn(Future.successful(SubmissionResponse.Error))
        when(mockLockRepository.release(declaration.chargeReference.value)).thenReturn(Future.unit)

        await(declarationSubmissionWorker.tap.pull()) shouldBe Some((declaration, SubmissionResponse.Error))

      }

      "return a declaration with a ParsingException response when there is a problem found in the declaration data" in new Setup {

        when(mockDeclarationsRepository.paidDeclarationsForEtmp).thenReturn(Source(Vector(declaration)))

        when(mockLockRepository.lock(declaration.chargeReference.value)).thenReturn(Future.successful(true))
        when(mockHodConnector.submit(declaration, isAmendment = false))
          .thenReturn(Future.successful(SubmissionResponse.ParsingException))
        when(mockLockRepository.release(declaration.chargeReference.value)).thenReturn(Future.unit)

        await(declarationSubmissionWorker.tap.pull()) shouldBe Some((declaration, SubmissionResponse.ParsingException))

      }

      "return a declaration with a Failed response when a Bad Request is received from DES" in new Setup {

        when(mockDeclarationsRepository.paidDeclarationsForEtmp).thenReturn(Source(Vector(declaration)))

        when(mockLockRepository.lock(declaration.chargeReference.value)).thenReturn(Future.successful(true))
        when(mockHodConnector.submit(declaration, isAmendment = false))
          .thenReturn(Future.successful(SubmissionResponse.Failed))
        when(mockDeclarationsRepository.setState(declaration.chargeReference, State.SubmissionFailed))
          .thenReturn(Future.successful(declaration))
        when(mockLockRepository.release(declaration.chargeReference.value)).thenReturn(Future.unit)

        await(declarationSubmissionWorker.tap.pull()) shouldBe Some((declaration, SubmissionResponse.Failed))

      }

      "reach no result if a Declaration is not successfully Locked" in new Setup {

        when(mockDeclarationsRepository.paidDeclarationsForEtmp).thenReturn(Source(Vector(declaration)))

        when(mockLockRepository.lock(declaration.chargeReference.value)).thenReturn(Future.successful(false))

        declarationSubmissionWorker.tap.pull().value shouldBe None

      }

      "throw a NonFatal exception is thrown processing a declaration and resumes to the next available declaration" in new Setup {

        val queuedDeclaration: Declaration = declaration.copy(randomChargeReference())

        when(mockDeclarationsRepository.paidDeclarationsForEtmp).thenReturn(
          Source(Vector(declaration, queuedDeclaration))
        )

        when(mockLockRepository.lock(declaration.chargeReference.value))
          .thenThrow(new RuntimeException("Test Exception"))

        when(mockLockRepository.lock(queuedDeclaration.chargeReference.value)).thenReturn(Future.successful(true))
        when(mockHodConnector.submit(queuedDeclaration, isAmendment = false))
          .thenReturn(Future.successful(SubmissionResponse.Submitted))
        when(mockDeclarationsRepository.setSentToEtmp(queuedDeclaration.chargeReference, sentToEtmp = true))
          .thenReturn(Future.successful(queuedDeclaration))
        when(mockLockRepository.release(queuedDeclaration.chargeReference.value)).thenReturn(Future.unit)

        await(declarationSubmissionWorker.tap.pull()) shouldBe Some((queuedDeclaration, SubmissionResponse.Submitted))

      }

      "throw a Fatal exception is thrown processing a declaration and stops the queue" in new Setup {

        when(mockDeclarationsRepository.paidDeclarationsForEtmp).thenReturn(Source(Vector(declaration)))
        when(mockLockRepository.lock(declaration.chargeReference.value))
          .thenThrow(new RuntimeException("Test Exception"))

        declarationSubmissionWorker.tap.pull().failed.map(_ shouldBe an[ControlThrowable])

      }

      "submit via the HipConnector instead of the HODConnector when feature.isUsingHip is true" in new HipSetup {

        when(mockDeclarationsRepository.paidDeclarationsForEtmp).thenReturn(Source(Vector(declaration)))

        when(mockLockRepository.lock(declaration.chargeReference.value)).thenReturn(Future.successful(true))
        when(mockHipConnector.submit(declaration, isAmendment = false))
          .thenReturn(Future.successful(HipSubmissionResponse.Submitted))
        when(mockDeclarationsRepository.setSentToEtmp(declaration.chargeReference, sentToEtmp = true))
          .thenReturn(Future.successful(declaration))
        when(mockLockRepository.release(declaration.chargeReference.value)).thenReturn(Future.unit)

        await(declarationSubmissionWorker.tap.pull()) shouldBe Some((declaration, HipSubmissionResponse.Submitted))

        org.mockito.Mockito.verifyNoInteractions(mockHodConnector)
      }
    }
  }
}
