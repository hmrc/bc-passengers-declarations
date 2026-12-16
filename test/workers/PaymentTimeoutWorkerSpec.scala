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

import helpers.Constants
import models.ChargeReference
import org.apache.pekko.stream.Materializer
import org.apache.pekko.stream.scaladsl.Source
import org.mockito.ArgumentMatchers.any
import org.mockito.Mockito
import org.mockito.Mockito.when
import org.scalatest.BeforeAndAfterEach
import org.scalatest.concurrent.Eventually
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec
import org.scalatestplus.play.guice.GuiceOneAppPerSuite
import play.api.Configuration
import play.api.test.Helpers.{await, defaultAwaitTimeout}
import repositories.{DefaultDeclarationsRepository, DefaultLockRepository}

import java.time.LocalDateTime
import scala.concurrent.ExecutionContext.Implicits.global
import scala.concurrent.Future

class PaymentTimeoutWorkerSpec
    extends AnyWordSpec
    with Matchers
    with GuiceOneAppPerSuite
    with BeforeAndAfterEach
    with Eventually
    with Constants {

  val mockDeclarationsRepository: DefaultDeclarationsRepository = Mockito.mock(classOf[DefaultDeclarationsRepository])
  val mockLockRepository: DefaultLockRepository                 = Mockito.mock(classOf[DefaultLockRepository])

  val config: Configuration = app.injector.instanceOf[Configuration]

  implicit val materializer: Materializer = app.injector.instanceOf[Materializer]

  override def beforeEach(): Unit = {
    super.beforeEach()
    Mockito.reset(mockDeclarationsRepository, mockLockRepository)
  }

  private val chargeReference: ChargeReference = ChargeReference(123)

  private def staleDeclarationsAre(chargeReferences: ChargeReference*): Unit =
    when(mockDeclarationsRepository.staleUnpaidDeclarations(any[LocalDateTime]()))
      .thenReturn(Source(chargeReferences.toList))

  trait Setup {
    lazy val paymentTimeoutWorker: PaymentTimeoutWorker = new PaymentTimeoutWorker(
      mockDeclarationsRepository,
      lockRepository = mockLockRepository,
      config = config
    )
  }

  "PaymentTimeoutWorker" when {
    ".tap" must {
      "delete stale unpaid declarations and return the charge reference of each one removed" in new Setup {
        staleDeclarationsAre(chargeReference)
        when(mockLockRepository.lock(chargeReference.value)).thenReturn(Future.successful(true))
        when(mockDeclarationsRepository.removeIfUnpaid(chargeReference)).thenReturn(Future.successful(true))

        await(paymentTimeoutWorker.tap.pull()) shouldBe Some(chargeReference)
      }

      "skip a stale declaration that is locked" in new Setup {
        val unlocked: ChargeReference = ChargeReference(456)
        staleDeclarationsAre(chargeReference, unlocked)
        when(mockLockRepository.lock(chargeReference.value)).thenReturn(Future.successful(false))
        when(mockLockRepository.lock(unlocked.value)).thenReturn(Future.successful(true))
        when(mockDeclarationsRepository.removeIfUnpaid(unlocked)).thenReturn(Future.successful(true))

        await(paymentTimeoutWorker.tap.pull()) shouldBe Some(unlocked)
        Mockito.verify(mockDeclarationsRepository, Mockito.never()).removeIfUnpaid(chargeReference)
      }

      "skip a stale declaration that is no longer unpaid when it is deleted" in new Setup {
        val stillUnpaid: ChargeReference = ChargeReference(456)
        staleDeclarationsAre(chargeReference, stillUnpaid)
        when(mockLockRepository.lock(any[Int]())).thenReturn(Future.successful(true))
        when(mockDeclarationsRepository.removeIfUnpaid(chargeReference)).thenReturn(Future.successful(false))
        when(mockDeclarationsRepository.removeIfUnpaid(stillUnpaid)).thenReturn(Future.successful(true))

        await(paymentTimeoutWorker.tap.pull()) shouldBe Some(stillUnpaid)
      }

      "look for declarations last updated before the payment timeout" in new Setup {
        staleDeclarationsAre()
        val captor = org.mockito.ArgumentCaptor.forClass(classOf[LocalDateTime])

        paymentTimeoutWorker.tap

        eventually {
          Mockito.verify(mockDeclarationsRepository).staleUnpaidDeclarations(captor.capture())
        }
        val expected = LocalDateTime.now(java.time.ZoneOffset.UTC).minusDays(14)
        java.time.Duration.between(captor.getValue, expected).abs().toMinutes shouldBe 0L
      }
    }
  }

}
