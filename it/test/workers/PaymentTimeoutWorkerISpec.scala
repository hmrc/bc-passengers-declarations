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

import com.typesafe.config.ConfigFactory
import helpers.IntegrationSpecCommonBase
import logger.TestLoggerAppender
import models.ChargeReference
import models.declarations.{Declaration, State}
import org.apache.pekko.stream.Materializer
import org.mongodb.scala.model.Filters
import org.scalatest.concurrent.Eventually
import org.scalatest.time.{Millis, Seconds, Span}
import play.api.{Application, Configuration}
import play.api.inject.guice.GuiceApplicationBuilder
import play.api.libs.json.Json
import play.api.test.Helpers.*
import repositories.{DeclarationsRepository, DefaultDeclarationsRepository, DefaultLockRepository}
import services.{ChargeReferenceService, ValidationService}
import uk.gov.hmrc.mongo.test.DefaultPlayMongoRepositorySupport
import utils.WireMockHelper
import org.mongodb.scala.bson.{BsonDateTime, BsonString, BsonValue}
import org.mongodb.scala.{Document, SingleObservableFuture}

import java.time.{LocalDateTime, ZoneOffset}
import scala.concurrent.ExecutionContext.Implicits.global
import scala.concurrent.TimeoutException

class PaymentTimeoutWorkerISpec
    extends IntegrationSpecCommonBase
    with WireMockHelper
    with DefaultPlayMongoRepositorySupport[Declaration] {

  lazy val validationService: ValidationService           = app.injector.instanceOf[ValidationService]
  implicit lazy val mat: Materializer                     = app.injector.instanceOf[Materializer]
  lazy val chargeReferenceService: ChargeReferenceService = app.injector.instanceOf[ChargeReferenceService]
  lazy val configuration: Configuration                   = app.injector.instanceOf[Configuration]

  override val repository = new DefaultDeclarationsRepository(
    mongoComponent,
    chargeReferenceService,
    validationService,
    configuration
  )

  val lockRepository: DefaultLockRepository = new DefaultLockRepository(mongoComponent)

  private lazy val builder: GuiceApplicationBuilder =
    new GuiceApplicationBuilder()
      .configure(
        "declarations.payment-no-response-timeout" -> "1 minute",
        "workers.payment-timeout-worker.interval"  -> "1 second"
      )

  override def fakeApplication(): Application = builder.build()

  override def beforeEach(): Unit = {
    super.beforeEach()
    await(repository.collection.deleteMany(Filters.empty()).toFuture())
    await(lockRepository.collection.deleteMany(Filters.empty()).toFuture())
  }

  "A payment timeout worker" should {

    val correlationId = "fe28db96-d9db-4220-9e12-f2d267267c29"

    "must log stale declarations" in {
      TestLoggerAppender.queue.dequeueAll(_ => true)

      val declarations = List(
        Declaration(
          ChargeReference(0),
          State.PendingPayment,
          None,
          sentToEtmp = false,
          None,
          correlationId,
          None,
          Json.obj(),
          Json.obj(),
          None,
          LocalDateTime.now(ZoneOffset.UTC).minusMinutes(5)
        ),
        Declaration(
          ChargeReference(1),
          State.PaymentFailed,
          None,
          sentToEtmp = false,
          None,
          correlationId,
          None,
          Json.obj(),
          Json.obj(),
          None,
          LocalDateTime.now(ZoneOffset.UTC).minusMinutes(5)
        ),
        Declaration(
          ChargeReference(2),
          State.PaymentCancelled,
          None,
          sentToEtmp = false,
          None,
          correlationId,
          None,
          Json.obj(),
          Json.obj(),
          None,
          LocalDateTime.now(ZoneOffset.UTC).minusMinutes(5)
        ),
        Declaration(
          ChargeReference(3),
          State.PendingPayment,
          None,
          sentToEtmp = false,
          None,
          correlationId,
          None,
          Json.obj(),
          Json.obj(),
          None,
          LocalDateTime.now(ZoneOffset.UTC)
        ),
        Declaration(
          ChargeReference(4),
          State.PendingPayment,
          None,
          sentToEtmp = false,
          None,
          correlationId,
          None,
          Json.obj(),
          Json.obj(),
          None,
          LocalDateTime.now(ZoneOffset.UTC)
        )
      )

      await(repository.collection.insertMany(declarations).toFuture())

      val worker = new PaymentTimeoutWorker(
        repository.asInstanceOf[DeclarationsRepository],
        lockRepository,
        configuration
      )

      TestLoggerAppender.queue.dequeueAll(_ => true)

      val staleDeclarations = List(
        worker.tap.pull().futureValue.get,
        worker.tap.pull().futureValue.get,
        worker.tap.pull().futureValue.get
      )

      staleDeclarations should contain.allOf(ChargeReference(0), ChargeReference(1), ChargeReference(2))

      val logEvents = List(
        TestLoggerAppender.queue.dequeue(),
        TestLoggerAppender.queue.dequeue(),
        TestLoggerAppender.queue.dequeue()
      )

      logEvents.map(_.getMessage) should contain.allOf(
        "Declaration 2 is stale, deleting",
        "Declaration 1 is stale, deleting",
        "Declaration 0 is stale, deleting"
      )

      // The worker deletes without waiting, so allow time for the last delete to land
      Eventually.eventually(Eventually.timeout(Span(5, Seconds)), Eventually.interval(Span(50, Millis))) {
        await(repository.collection.find().collect().toFuture().map(_.toList)).size shouldBe 2
      }
    }

    "must not log locked stale records" in {

      TestLoggerAppender.queue.dequeueAll(_ => true)

      val declarations = List(
        Declaration(
          ChargeReference(0),
          State.PendingPayment,
          None,
          sentToEtmp = false,
          None,
          correlationId,
          None,
          Json.obj(),
          Json.obj(),
          None,
          LocalDateTime.now(ZoneOffset.UTC).minusMinutes(5)
        ),
        Declaration(
          ChargeReference(1),
          State.PendingPayment,
          None,
          sentToEtmp = false,
          None,
          correlationId,
          None,
          Json.obj(),
          Json.obj(),
          None,
          LocalDateTime.now(ZoneOffset.UTC).minusMinutes(5)
        ),
        Declaration(
          ChargeReference(2),
          State.PendingPayment,
          None,
          sentToEtmp = false,
          None,
          correlationId,
          None,
          Json.obj(),
          Json.obj(),
          None,
          LocalDateTime.now(ZoneOffset.UTC)
        )
      )

      await(repository.collection.insertMany(declarations).toFuture())
      await(lockRepository.lock(0))

      val worker = new PaymentTimeoutWorker(
        repository.asInstanceOf[DeclarationsRepository],
        lockRepository,
        Configuration(ConfigFactory.load(System.getProperty("config.resource")))
      )

      val chargeReference = worker.tap.pull().futureValue.get
      chargeReference.value shouldBe 1
    }

    "must lock stale records when it processes them" in {

      val declarations = List(
        Declaration(
          ChargeReference(0),
          State.PendingPayment,
          None,
          sentToEtmp = false,
          None,
          correlationId,
          None,
          Json.obj(),
          Json.obj(),
          None,
          LocalDateTime.now(ZoneOffset.UTC).minusMinutes(5)
        ),
        Declaration(
          ChargeReference(1),
          State.PaymentFailed,
          None,
          sentToEtmp = false,
          None,
          correlationId,
          None,
          Json.obj(),
          Json.obj(),
          None,
          LocalDateTime.now(ZoneOffset.UTC).minusMinutes(5)
        ),
        Declaration(
          ChargeReference(2),
          State.PendingPayment,
          None,
          sentToEtmp = false,
          None,
          correlationId,
          None,
          Json.obj(),
          Json.obj(),
          None,
          LocalDateTime.now(ZoneOffset.UTC)
        )
      )

      await(repository.collection.insertMany(declarations).toFuture())

      val worker = new PaymentTimeoutWorker(
        repository.asInstanceOf[DeclarationsRepository],
        lockRepository,
        Configuration(ConfigFactory.load(System.getProperty("config.resource")))
      )

      worker.tap.pull().futureValue
      worker.tap.pull().futureValue

      lockRepository.isLocked(0).futureValue shouldBe true
      lockRepository.isLocked(1).futureValue shouldBe true
      lockRepository.isLocked(2).futureValue shouldBe false
    }

    "must continue to process data" in {

      val declarations = List(
        Declaration(
          ChargeReference(0),
          State.PendingPayment,
          None,
          sentToEtmp = false,
          None,
          correlationId,
          None,
          Json.obj(),
          Json.obj(),
          None,
          LocalDateTime.now(ZoneOffset.UTC).minusMinutes(5)
        ),
        Declaration(
          ChargeReference(1),
          State.PendingPayment,
          None,
          sentToEtmp = false,
          None,
          correlationId,
          None,
          Json.obj(),
          Json.obj(),
          None,
          LocalDateTime.now(ZoneOffset.UTC).minusMinutes(5)
        )
      )

      await(repository.collection.insertMany(declarations).toFuture())

      val worker = new PaymentTimeoutWorker(
        repository.asInstanceOf[DeclarationsRepository],
        lockRepository,
        configuration
      )

      await(worker.tap.pull()) shouldBe defined
      await(worker.tap.pull()) shouldBe defined
      assertThrows[TimeoutException] {
        await(worker.tap.pull())
      }
    }
    "must delete stale legacy declarations that cannot be read as a Declaration" in {
      TestLoggerAppender.queue.dequeueAll(_ => true)

      val old          = LocalDateTime.now(ZoneOffset.UTC).minusDays(30)
      val legacyStale  = ChargeReference(10)
      val legacyDate   = ChargeReference(11)
      val legacyRecent = ChargeReference(12)
      val legacyPaid   = ChargeReference(13)

      // Pre-2021 shape: no journeyData and no sentToEtmp, so it can't be decoded as a Declaration
      def legacy(chargeReference: ChargeReference, state: String, lastUpdated: BsonValue): Document =
        Document(
          "_id"           -> chargeReference.toString,
          "state"         -> state,
          "correlationId" -> correlationId,
          "data"          -> Document(),
          "lastUpdated"   -> lastUpdated
        )

      await(
        mongoComponent.database
          .getCollection("declarations")
          .insertMany(
            Seq(
              legacy(legacyStale, "pending-payment", BsonString(old.toString)),
              legacy(legacyDate, "payment-failed", BsonDateTime(old.toInstant(ZoneOffset.UTC).toEpochMilli)),
              legacy(legacyRecent, "pending-payment", BsonString(LocalDateTime.now(ZoneOffset.UTC).toString)),
              legacy(legacyPaid, "paid", BsonString(old.toString))
            )
          )
          .toFuture()
      )

      val worker = new PaymentTimeoutWorker(
        repository.asInstanceOf[DeclarationsRepository],
        lockRepository,
        configuration
      )

      List(worker.tap.pull().futureValue.get, worker.tap.pull().futureValue.get) should contain.allOf(
        legacyStale,
        legacyDate
      )

      val remainingIds = await(
        mongoComponent.database.getCollection("declarations").find().collect().toFuture()
      ).map(_("_id").asString().getValue)

      remainingIds should contain theSameElementsAs Seq(legacyRecent.toString, legacyPaid.toString)
    }

    "must not delete a declaration that was paid after it was picked up" in {
      val chargeReference        = ChargeReference(20)
      val declarationsRepository = repository.asInstanceOf[DeclarationsRepository]

      await(
        repository.collection
          .insertOne(
            Declaration(
              chargeReference,
              State.Paid,
              None,
              sentToEtmp = false,
              None,
              correlationId,
              None,
              Json.obj(),
              Json.obj(),
              None,
              LocalDateTime.now(ZoneOffset.UTC).minusMinutes(5)
            )
          )
          .toFuture()
      )

      declarationsRepository.removeIfUnpaid(chargeReference).futureValue shouldBe false
      declarationsRepository.get(chargeReference).futureValue            shouldBe defined
    }
  }
}
