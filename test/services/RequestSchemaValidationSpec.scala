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

package services

import helpers.Constants
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec
import org.scalatestplus.play.guice.GuiceOneAppPerSuite
import play.api.libs.json.{JsArray, JsObject, JsString, Json}
import play.api.test.Injecting

class RequestSchemaValidationSpec
    extends AnyWordSpec
    with Matchers
    with GuiceOneAppPerSuite
    with Injecting
    with Constants {

  private lazy val validationService: ValidationService = inject[ValidationService]
  private lazy val validator: Validator                 = validationService.get("declarationsRequestSchema.json")

  "the request schema" should {

    "accept a declaration with no declarationVaping section" in {
      validator.validate(declarationData) shouldBe empty
    }

    "accept a declaration with a declarationVaping section" in {
      validator.validate(declarationDataWithVaping) shouldBe empty
    }

    "reject a declarationVaping section with an unknown field" in {
      val invalid = declarationDataWithVaping.deepMerge(
        Json.obj(
          "simpleDeclarationRequest" -> Json.obj(
            "requestDetail" -> Json.obj(
              "declarationVaping" -> Json.obj("notARealField" -> "oops")
            )
          )
        )
      )

      validator.validate(invalid) should not be empty
    }

    "reject a declarationVaping item with a non-decimal-string goodsValue" in {
      val invalid = declarationDataWithVaping.deepMerge(
        Json.obj(
          "simpleDeclarationRequest" -> Json.obj(
            "requestDetail" -> Json.obj(
              "declarationVaping" -> Json.obj(
                "declarationItemVaping" -> Json.arr(Json.obj("goodsValue" -> "not-a-number"))
              )
            )
          )
        )
      )

      validator.validate(invalid) should not be empty
    }
  }

  "the request schema valueCurrencyName" when {

    val itemSections: Seq[(String, String, JsObject)] = Seq(
      ("declarationAlcohol", "declarationItemAlcohol", declarationAlcohol),
      ("declarationTobacco", "declarationItemTobacco", declarationTobacco),
      ("declarationOther", "declarationItemOther", declarationOther),
      ("declarationVaping", "declarationItemVaping", declarationVaping)
    )

    def withCurrencyName(section: String, itemsKey: String, sectionData: JsObject, name: String): JsObject = {
      val items        = (sectionData \ itemsKey)
        .as[JsArray]
        .value
        .map(_.as[JsObject] + ("valueCurrencyName" -> JsString(name)))
      val updatedItems = sectionData + (itemsKey -> JsArray(items))

      declarationDataWithVaping.deepMerge(
        Json.obj("simpleDeclarationRequest" -> Json.obj("requestDetail" -> Json.obj(section -> updatedItems)))
      )
    }

    val congoleseFrancsEnglish = "Democratic Republic of Congo francs (CDF)"
    val congoleseFrancsWelsh   = "Ffranc Gweriniaeth Ddemocrataidd y Congo (CDF)"

    itemSections.foreach { case (section, itemsKey, sectionData) =>
      s"the item is in $section" should {

        s"accept the English CDF currency name (${congoleseFrancsEnglish.length} characters)" in {
          validator.validate(withCurrencyName(section, itemsKey, sectionData, congoleseFrancsEnglish)) shouldBe empty
        }

        s"accept the Welsh CDF currency name (${congoleseFrancsWelsh.length} characters)" in {
          validator.validate(withCurrencyName(section, itemsKey, sectionData, congoleseFrancsWelsh)) shouldBe empty
        }

        "accept a currency name of exactly 60 characters" in {
          validator.validate(withCurrencyName(section, itemsKey, sectionData, "A" * 60)) shouldBe empty
        }

        "reject a currency name longer than 60 characters" in {
          validator.validate(withCurrencyName(section, itemsKey, sectionData, "A" * 61)) should not be empty
        }

        "reject an empty currency name" in {
          validator.validate(withCurrencyName(section, itemsKey, sectionData, "")) should not be empty
        }
      }
    }
  }
}
