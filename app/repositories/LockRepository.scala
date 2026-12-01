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

import com.mongodb.{ErrorCategory, MongoException, MongoWriteException}
import javax.inject.{Inject, Singleton}
import models.Lock
import org.bson.BsonDocument
import org.mongodb.scala.model.Filters
import org.mongodb.scala.model.Filters.equal
import org.mongodb.scala.model.{IndexModel, IndexOptions, Projections}
import play.api.{Configuration, Logger}
import org.mongodb.scala.model.Indexes.ascending
import uk.gov.hmrc.mongo.MongoComponent
import uk.gov.hmrc.mongo.play.json.{Codecs, PlayMongoRepository}

import java.time.{LocalDateTime, ZoneOffset}
import java.util.concurrent.TimeUnit
import scala.concurrent.{ExecutionContext, Future}
import scala.util.control.NonFatal

@Singleton
class DefaultLockRepository @Inject() (
  mongoComponent: MongoComponent,
  config: Configuration = Configuration.empty
)(implicit ec: ExecutionContext)
    extends PlayMongoRepository[Lock](
      collectionName = "locks",
      mongoComponent = mongoComponent,
      domainFormat = Lock.formats,
      indexes = Seq(
        IndexModel(
          ascending("lastUpdatedDate"),
          IndexOptions()
            .name("locks-index-2")
            .expireAfter(300, TimeUnit.SECONDS)
        )
      )
    )
    with LockRepository {

  val started: Future[Unit] = Future.unit

  private val logger        = Logger(this.getClass)
  private val diagnosticIds = config.getOptional[Seq[Int]]("locks.diagnostic-ids").getOrElse(Seq.empty).toSet

  override def lock(id: Int): Future[Boolean] =
    collection.insertOne(Lock(id)).toFuture().map(_ => true).recoverWith {
      case error: MongoWriteException if error.getError.getCategory == ErrorCategory.DUPLICATE_KEY =>
        if (diagnosticIds.contains(id)) {
          logger.info(s"Duplicate lock insert: id=$id, ${errorDetails(error)}")
          logExistingLock(id).map(_ => false)
        } else Future.successful(false)
      case NonFatal(error)                                                                         =>
        logger.warn(s"Lock insert failed: id=$id, ${errorDetails(error)}")
        Future.successful(false)
    }

  private def errorDetails(error: Throwable): String = error match {
    case mongo: MongoException => s"exception=${mongo.getClass.getSimpleName}, code=${mongo.getCode}"
    case other                 => s"exception=${other.getClass.getSimpleName}"
  }

  private def readLockTimestamps(id: Int): Future[Option[BsonDocument]] =
    collection
      .withDocumentClass[BsonDocument]()
      .find(equal("_id", id))
      .projection(Projections.fields(Projections.include("lastUpdatedDate", "lastUpdated"), Projections.excludeId()))
      .first()
      .toFutureOption()

  private def logExistingLock(id: Int): Future[Unit] =
    Future.unit
      .flatMap(_ => readLockTimestamps(id))
      .map {
        case Some(doc) =>
          def fieldType(name: String): String = Option(doc.get(name)).fold("missing")(_.getBsonType.name())
          logger.info(
            s"Existing lock: id=$id, lastUpdatedDateType=${fieldType("lastUpdatedDate")}, " +
              s"lastUpdatedType=${fieldType("lastUpdated")}, timestamps=${doc.toJson()}"
          )
        case None      =>
          logger.info(s"No lock found at diagnostic read: id=$id")
      }
      .recover { case NonFatal(error) =>
        logger.warn(s"Lock diagnostic read failed: id=$id, ${errorDetails(error)}")
      }

  override def release(id: Int): Future[Unit] =
    collection.findOneAndDelete(equal("_id", Codecs.toBson(id))).map(_ => ()).head().fallbackTo(Future.successful(()))

  override def isLocked(id: Int): Future[Boolean] = collection
    .find(equal("_id", Codecs.toBson(id)))
    .first()
    .toFuture()
    .map {
      case locks if locks != null => true
      case _                      => false
    }

  override def removeMatchingLegacyLock(id: Int, timestamp: String): Future[Boolean] =
    collection
      .deleteOne(
        Filters.and(
          equal("_id", id),
          Filters.exists("lastUpdatedDate", false),
          equal("lastUpdated", timestamp)
        )
      )
      .toFuture()
      .map(_.getDeletedCount == 1)

  override def removeLegacyLocksOlderThanTtl(ttlSeconds: Long = 300): Future[Long] = {

    val threshold = LocalDateTime.now(ZoneOffset.UTC).minusSeconds(ttlSeconds)
    val filter    = Filters.and(
      Filters.exists("lastUpdatedDate", exists = false),
      Filters.lt("lastUpdated", threshold)
    )
    collection.deleteMany(filter).toFuture().map(_.getDeletedCount)
  }
}

trait LockRepository {

  val started: Future[Unit]
  def lock(id: Int): Future[Boolean]
  def release(id: Int): Future[Unit]
  def isLocked(id: Int): Future[Boolean]
  def removeMatchingLegacyLock(id: Int, timestamp: String): Future[Boolean]
  def removeLegacyLocksOlderThanTtl(ttlSeconds: Long): Future[Long]
}
