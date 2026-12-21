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

package repositories

import com.google.inject.{Inject, Singleton}
import com.mongodb.client.model.Accumulators.{first, sum}
import models.*
import models.declarations.{Declaration, State}
import org.apache.pekko.NotUsed
import org.apache.pekko.stream.scaladsl.Source
import org.bson.{BsonDocument, BsonValue}
import org.bson.conversions.Bson
import org.mongodb.scala.model.Aggregates.{`match`, group}
import org.mongodb.scala.model.Filters.*
import org.mongodb.scala.model.Indexes.ascending
import org.mongodb.scala.model.*
import play.api.{Configuration, Logger}
import play.api.libs.json.{JsArray, JsObject, Json}
import services.{ChargeReferenceService, ValidationService, Validator}
import uk.gov.hmrc.mongo.MongoComponent
import uk.gov.hmrc.mongo.play.json.{Codecs, PlayMongoRepository}

import java.time.{LocalDateTime, ZoneOffset}
import java.util.Date
import scala.concurrent.duration.DurationInt
import scala.concurrent.{Await, ExecutionContext, Future}
import scala.util.Try

@Singleton
class DefaultDeclarationsRepository @Inject() (
  mongoComponent: MongoComponent,
  chargeReferenceService: ChargeReferenceService,
  validationService: ValidationService,
  config: Configuration
)(implicit val ec: ExecutionContext)
    extends PlayMongoRepository[Declaration](
      collectionName = "declarations",
      mongoComponent = mongoComponent,
      domainFormat = Declaration.format,
      indexes = Seq(
        IndexModel(ascending("state"), IndexOptions().name("declarations-state-index")),
        IndexModel(ascending("amendState"), IndexOptions().name("declarations-amendState-index")),
        IndexModel(ascending("sentToEtmp"), IndexOptions().name("declarations-sentToEtmp-index")),
        IndexModel(ascending("amendSentToEtmp"), IndexOptions().name("declarations-amendSentToEtmp-index"))
      ),
      replaceIndexes = true // drop and recreate again
    )
    with DeclarationsRepository {

  override lazy val requiresTtlIndex: Boolean = false

  private val logger: Logger = Logger(this.getClass)

  private def validator(schemaVersion: String): Validator = {
    val schema = config.get[String](s"declarations.schemas.$schemaVersion")
    validationService.get(schema)
  }

  val started: Future[Unit] = Future.unit

  override def insert(
    data: JsObject,
    correlationId: String,
    sentToEtmp: Boolean
  ): Future[Either[List[String], Declaration]] =
    chargeReferenceService.nextChargeReference().flatMap { id =>
      val json             = data deepMerge id
      val validationErrors = validator("request").validate(json)

      if (validationErrors.isEmpty) {

        val declaration = Declaration(
          chargeReference = id,
          state = State.PendingPayment,
          sentToEtmp = sentToEtmp,
          journeyData = json.apply("journeyData").as[JsObject],
          data = json - "journeyData",
          correlationId = correlationId
        )

        collection.insertOne(declaration).toFuture().map(_ => Right(declaration))
      } else {
        Future.successful(Left(validationErrors))
      }
    }

  override def insertAmendment(
    amendmentData: JsObject,
    correlationId: String,
    id: ChargeReference
  ): Future[Declaration] = {

    val declarations = Await
      .ready(
        awaitable = get(id) map (declaration =>
          Declaration(
            chargeReference = declaration.map(_.chargeReference).get,
            state = declaration.map(_.state).get,
            amendState = Some(State.PendingPayment),
            sentToEtmp = declaration.map(_.sentToEtmp).get,
            amendSentToEtmp = Some(false),
            correlationId = declaration.map(_.correlationId).get,
            amendCorrelationId = Some(correlationId),
            journeyData = amendmentData("journeyData").as[JsObject],
            data = declaration.map(_.data).get,
            amendData = Some((amendmentData - "journeyData").as[JsObject]),
            lastUpdated = LocalDateTime.now(ZoneOffset.UTC)
          )
        ),
        atMost = 2 seconds
      )
      .value
      .get
      .get

    collection
      .findOneAndReplace(
        filter = equal("_id", id.toString),
        replacement = declarations,
        options = FindOneAndReplaceOptions().upsert(false).returnDocument(ReturnDocument.AFTER)
      )
      .toFuture()

  }

  override def get(id: ChargeReference): Future[Option[Declaration]] =
    collection.find(equal("_id", id.toString)).first().toFutureOption()

  override def get(retrieveDeclarationRequest: PreviousDeclarationRequest): Future[Option[DeclarationResponse]] =
    collection
      .find(
        and(
          regex("_id", retrieveDeclarationRequest.referenceNumber, "i"),
          regex(
            "data.simpleDeclarationRequest.requestDetail.personalDetails.lastName",
            retrieveDeclarationRequest.lastName,
            "i"
          ),
          equal("state", "paid"),
          and(
            or(
              exists("amendState", exists = false),
              equal("amendState", "paid"),
              equal("amendState", "pending-payment")
            )
          )
        )
      )
      .first()
      .toFuture()
      .map[Option[DeclarationResponse]] {
        case dec if Option(dec).isDefined =>
          Option(
            DeclarationResponse(
              dec.journeyData.value("euCountryCheck").as[String],
              dec.journeyData.value("arrivingNICheck").as[Boolean],
              dec.journeyData.value("ageOver17").as[Boolean],
              dec.journeyData.\("isUKResident").asOpt[Boolean],
              dec.journeyData.value("privateCraft").as[Boolean],
              dec.journeyData.value("userInformation").as[JsObject],
              dec.journeyData.value("calculatorResponse").as[JsObject].\("calculation").as[JsObject],
              dec.data
                .value("simpleDeclarationRequest")
                .as[JsObject]
                .\("requestDetail")
                .as[JsObject]
                .\("liabilityDetails")
                .as[JsObject],
              dec.journeyData.value("purchasedProductInstances").as[JsArray],
              dec.journeyData.\("amendmentCount").asOpt[Int],
              dec.journeyData.\("deltaCalculation").asOpt[JsObject],
              Some(dec.amendState.map(_.toString).getOrElse("None"))
            )
          )
        case _                            => Option.empty
      }

  override def remove(id: ChargeReference): Future[Option[Declaration]] =
    collection.findOneAndDelete(equal("_id", Codecs.toBson(id))).headOption()

  override def setState(id: ChargeReference, state: State): Future[Declaration] =
    collection
      .findOneAndUpdate(
        equal("_id", Codecs.toBson(id)),
        Updates.combine(
          Updates.set("state", Codecs.toBson(state)),
          Updates.set("lastUpdated", Codecs.toBson(LocalDateTime.now(ZoneOffset.UTC)))
        ),
        options = FindOneAndUpdateOptions().upsert(false).returnDocument(ReturnDocument.AFTER)
      )
      .toFuture()

  override def setAmendState(id: ChargeReference, state: State): Future[Declaration] =
    collection
      .findOneAndUpdate(
        equal("_id", Codecs.toBson(id)),
        Updates.combine(
          Updates.set("amendState", Codecs.toBson(Some(state))),
          Updates.set("lastUpdated", Codecs.toBson(LocalDateTime.now(ZoneOffset.UTC)))
        ),
        options = FindOneAndUpdateOptions().upsert(false).returnDocument(ReturnDocument.AFTER)
      )
      .toFuture()

  override def setSentToEtmp(id: ChargeReference, sentToEtmp: Boolean): Future[Declaration] =
    collection
      .findOneAndUpdate(
        equal("_id", Codecs.toBson(id)),
        Updates.set("sentToEtmp", Codecs.toBson(sentToEtmp)),
        options = FindOneAndUpdateOptions().upsert(false).returnDocument(ReturnDocument.AFTER)
      )
      .toFuture()

  override def setAmendSentToEtmp(id: ChargeReference, amendSentToEtmp: Boolean): Future[Declaration] =
    collection
      .findOneAndUpdate(
        equal("_id", Codecs.toBson(id)),
        Updates.set("amendSentToEtmp", Codecs.toBson(amendSentToEtmp)),
        options = FindOneAndUpdateOptions().upsert(false).returnDocument(ReturnDocument.AFTER)
      )
      .toFuture()

  private val unpaidStateFilter: Bson =
    or(
      equal("state", "pending-payment"),
      equal("state", "payment-cancelled"),
      equal("state", "payment-failed")
    )

  override def unpaidDeclarations: Source[Declaration, NotUsed] =
    Source.fromPublisher {
      collection.find(unpaidStateFilter)
    }

  /*
   * Only the _id is read, so documents that can no longer be decoded as a Declaration
   * (e.g. created before journeyData/sentToEtmp became mandatory) are still found and timed out.
   * lastUpdated is normally stored as an ISO-8601 string, which sorts chronologically; a BSON date
   * is matched as well in case any legacy document stores it that way.
   */
  override def staleUnpaidDeclarations(olderThan: LocalDateTime): Source[ChargeReference, NotUsed] = {
    val lastUpdatedBefore = or(
      lt("lastUpdated", olderThan.toString),
      lt("lastUpdated", Date.from(olderThan.toInstant(ZoneOffset.UTC)))
    )

    Source
      .fromPublisher(
        collection
          .find[BsonDocument](and(unpaidStateFilter, lastUpdatedBefore))
          .projection(Projections.include("_id"))
      )
      .mapConcat { document =>
        val id = Try(document.getString("_id").getValue).toOption
        id.flatMap(ChargeReference.apply) match {
          case Some(chargeReference) => List(chargeReference)
          case None                  =>
            logger.warn(
              s"Skipping declaration with invalid _id: ${document.get("_id")}"
            )
            Nil
        }
      }
  }

  override def removeIfUnpaid(id: ChargeReference): Future[Boolean] =
    collection
      .deleteOne(and(equal("_id", Codecs.toBson(id)), unpaidStateFilter))
      .toFuture()
      .map(_.getDeletedCount == 1)

  override def unpaidAmendments: Source[Declaration, NotUsed] =
    Source.fromPublisher {
      collection.find(filter =
        Filters.and(
          equal("state", "paid"),
          Filters.or(
            equal("amendState", "pending-payment"),
            equal("amendState", "payment-cancelled"),
            equal("amendState", "payment-failed")
          )
        )
      )
    }

  private val paidDeclarationsForEtmpFilter =
    and(equal("state", "paid"), equal("sentToEtmp", false))

  private val paidAmendmentsForEtmpFilter =
    and(
      equal("state", "paid"),
      equal("sentToEtmp", true),
      equal("amendState", "paid"),
      equal("amendSentToEtmp", false)
    )

  private val holdVapingSubmissions: Boolean = config.get[Boolean]("feature.holdVapingSubmissions")

  private def excludingVapingIfHeld(filter: Bson, dataField: String): Bson =
    if (holdVapingSubmissions) {
      and(filter, exists(s"$dataField.simpleDeclarationRequest.requestDetail.declarationVaping", exists = false))
    } else {
      filter
    }

  override def paidDeclarationsForEtmp: Source[Declaration, NotUsed] =
    Source.fromPublisher {
      collection.find(excludingVapingIfHeld(paidDeclarationsForEtmpFilter, "data"))
    }

  override def paidAmendmentsForEtmp: Source[Declaration, NotUsed] =
    Source.fromPublisher {
      collection.find(excludingVapingIfHeld(paidAmendmentsForEtmpFilter, "amendData"))
    }

  override def paidDeclarationsForDeletion: Source[Declaration, NotUsed] = {

    val filters = Filters.and(
      Filters.equal("state", "paid"),
      Filters.equal("sentToEtmp", true),
      Filters.or(
        Filters.and(
          Filters.exists("amendState", exists = false),
          Filters.exists("amendSentToEtmp", exists = false)
        ),
        Filters.and(
          Filters.equal("amendState", "paid"),
          Filters.equal("amendSentToEtmp", true)
        )
      )
    )

    Source.fromPublisher {
      collection.find(filter = filters)
    }
  }

  override def failedDeclarations: Source[Declaration, NotUsed] =
    Source.fromPublisher {
      collection.find(equal("state", "submission-failed"))
    }

  override def failedAmendments: Source[Declaration, NotUsed] =
    Source.fromPublisher {
      collection.find(equal("amendState", Codecs.toBson("submission-failed")))
    }

  override def metricsCount: Source[DeclarationsStatus, NotUsed] = {

    def declarationsStatusCount: Future[List[DeclarationsStatusCount]] = collection
      .aggregate[BsonValue](
        List(`match`(exists("state", true)), group("$state", first("messageState", "$state"), sum("count", 1)))
      )
      .toFuture()
      .map(_.toList.map(Codecs.fromBson[DeclarationsStatusCount]))

    Source.unfoldAsync[Boolean, DeclarationsStatus](true) {
      case true  => declarationsStatusCount.map(ds => Some((false, DeclarationsStatusCount.toDeclarationsStatus(ds))))
      case false => Future.successful(None)
    }
  }

  override def declarationsCount: Future[DeclarationsCount] =
    for {
      total                   <- collection.countDocuments().toFuture()
      paidDeclarationsNotSent <- collection.countDocuments(paidDeclarationsForEtmpFilter).toFuture()
      paidAmendmentsNotSent   <- collection.countDocuments(paidAmendmentsForEtmpFilter).toFuture()
    } yield DeclarationsCount(total, paidDeclarationsNotSent, paidAmendmentsNotSent)

  private implicit def toJson(chargeReference: ChargeReference): JsObject =
    Json.obj(
      "simpleDeclarationRequest" -> Json.obj(
        "requestCommon" -> Json.obj(
          "acknowledgementReference" -> (chargeReference.toString + "0")
        ),
        "requestDetail" -> Json.obj(
          "declarationHeader" -> Json.obj(
            "chargeReference" -> chargeReference.toString
          )
        )
      )
    )
}

trait DeclarationsRepository {

  val started: Future[Unit]
  def insert(data: JsObject, correlationId: String, sentToEtmp: Boolean): Future[Either[List[String], Declaration]]
  def insertAmendment(amendData: JsObject, correlationId: String, id: ChargeReference): Future[Declaration]
  def get(id: ChargeReference): Future[Option[Declaration]]
  def get(retrieveDeclarationRequest: PreviousDeclarationRequest): Future[Option[DeclarationResponse]]
  def remove(id: ChargeReference): Future[Option[Declaration]]
  def setState(id: ChargeReference, state: State): Future[Declaration]
  def setAmendState(id: ChargeReference, amendState: State): Future[Declaration]
  def setSentToEtmp(id: ChargeReference, sentToEtmp: Boolean): Future[Declaration]
  def setAmendSentToEtmp(id: ChargeReference, amendSentToEtmp: Boolean): Future[Declaration]
  def unpaidDeclarations: Source[Declaration, NotUsed]
  def staleUnpaidDeclarations(olderThan: LocalDateTime): Source[ChargeReference, NotUsed]
  def removeIfUnpaid(id: ChargeReference): Future[Boolean]
  def unpaidAmendments: Source[Declaration, NotUsed]
  def paidDeclarationsForEtmp: Source[Declaration, NotUsed]
  def paidAmendmentsForEtmp: Source[Declaration, NotUsed]
  def paidDeclarationsForDeletion: Source[Declaration, NotUsed]
  def failedDeclarations: Source[Declaration, NotUsed]
  def failedAmendments: Source[Declaration, NotUsed]
  def metricsCount: Source[DeclarationsStatus, NotUsed]
  def declarationsCount: Future[DeclarationsCount]
}
