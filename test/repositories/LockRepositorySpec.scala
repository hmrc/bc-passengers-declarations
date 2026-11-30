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

import ch.qos.logback.classic.{Logger => LogbackLogger}
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import com.mongodb.MongoException
import helpers.Constants
import helpers.MongoTestUtils.givenAnExistingDocument
import models.Lock
import org.bson.BsonDocument
import org.mockito.ArgumentMatchers.any
import org.mockito.Mockito.{doReturn, mock, spy, when}
import org.mongodb.scala.{MongoCollection, ObservableFuture, Observer, SingleObservable}
import org.mongodb.scala.model.Filters
import org.mongodb.scala.result.InsertOneResult
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec
import org.scalatestplus.play.guice.GuiceOneAppPerSuite
import org.slf4j.LoggerFactory
import play.api.Configuration
import play.api.test.Helpers.{await, defaultAwaitTimeout}
import uk.gov.hmrc.mongo.test.DefaultPlayMongoRepositorySupport

import scala.concurrent.ExecutionContext.Implicits.global
import scala.jdk.CollectionConverters.*

class LockRepositorySpec
    extends AnyWordSpec
    with Matchers
    with GuiceOneAppPerSuite
    with DefaultPlayMongoRepositorySupport[Lock]
    with Constants {

  override protected val repository: DefaultLockRepository = new DefaultLockRepository(
    mongoComponent = mongoComponent,
    config = Configuration("locks.diagnostic-ids" -> Seq(101, 102))
  )

  override lazy val checkTtlIndex: Boolean = false
  // each lock defines it's own expiry, so doesn't rely on ttl indexes

  implicit val inCollection: MongoCollection[Lock] = repository.collection

  private def logsDuring(test: => Unit): List[String] = {
    val logger   = LoggerFactory.getLogger(classOf[DefaultLockRepository]).asInstanceOf[LogbackLogger]
    val appender = new ListAppender[ILoggingEvent]()
    appender.start()
    logger.addAppender(appender)
    try {
      test
      appender.list.asScala.map(_.getFormattedMessage).toList
    } finally {
      logger.detachAppender(appender)
      appender.stop()
    }
  }

  "LockRepository" when {
    ".lock" in {
      await(repository.lock(1)) shouldBe true
    }

    ".lock diagnostics" must {
      "report raw legacy timestamp types for a selected id and leave the lock in place" in {
        val rawLocks = repository.collection.withDocumentClass[BsonDocument]()
        val legacy   = BsonDocument.parse("""{"_id":101,"lastUpdated":"2020-01-01T00:00:00","unrelated":"private"}""")
        await(rawLocks.insertOne(legacy).toFuture())

        val logs = logsDuring(await(repository.lock(101)) shouldBe false)
        logs.exists(line => line.contains("Duplicate lock insert: id=101") && line.contains("code=11000")) shouldBe true
        val entry = logs.find(_.contains("Existing lock: id=101")).get
        entry                                                        should include("lastUpdatedDateType=missing")
        entry                                                        should include("lastUpdatedType=STRING")
        entry                                                        should include("2020-01-01T00:00:00")
        entry                                                        should not include "unrelated"
        await(rawLocks.find(Filters.equal("_id", 101)).toFuture()) shouldBe Seq(legacy)
      }

      "return false and log the cause for a non-duplicate insert error" in {
        val subject = spy(repository)
        val broken  = mock(classOf[MongoCollection[Lock]])
        doReturn(broken).when(subject).collection
        when(broken.insertOne(any[Lock]())).thenReturn(new SingleObservable[InsertOneResult] {
          override def subscribe(observer: Observer[? >: InsertOneResult]): Unit =
            observer.onError(new MongoException(13, "unauthorized"))
        })

        val logs = logsDuring(await(subject.lock(102)) shouldBe false)
        logs should contain("Lock insert failed: id=102, exception=MongoException, code=13")
      }

      "return false even if the diagnostic lookup fails after a duplicate insert" in {
        await(repository.lock(102)) shouldBe true
        val subject = spy(repository)
        doReturn(repository.collection).doThrow(new MongoException(13, "unauthorized")).when(subject).collection

        val logs = logsDuring(await(subject.lock(102)) shouldBe false)
        logs                              should contain("Lock diagnostic read failed: id=102, exception=MongoException, code=13")
        await(repository.isLocked(102)) shouldBe true
      }

      "keep ordinary duplicate lock attempts quiet" in {
        await(repository.lock(1)) shouldBe true
        val logs = logsDuring(await(repository.lock(1)) shouldBe false)
        logs shouldBe empty
      }
    }

    ".release" must {
      "find a lock document and removes it from the database" in {
        givenAnExistingDocument(Lock(1))

        await(repository.release(1)) shouldBe ()

        repository.collection.find(Filters.equal("_id", 1)).toFuture().futureValue `shouldBe` Seq.empty[Lock]
      }

      "find no matching lock documents, throws no exception" in {
        await(repository.release(1))
      }
    }

    ".isLocked" must {
      "return true when a lock document is found" in {
        givenAnExistingDocument(Lock(1))

        await(repository.isLocked(1)) shouldBe true
      }

      "return false when no document found" in {
        await(repository.isLocked(1)) shouldBe false
      }
    }
  }
}
