/****************************************************************
 * Licensed to the Apache Software Foundation (ASF) under one   *
 * or more contributor license agreements.  See the NOTICE file *
 * distributed with this work for additional information        *
 * regarding copyright ownership.  The ASF licenses this file   *
 * to you under the Apache License, Version 2.0 (the            *
 * "License"); you may not use this file except in compliance   *
 * with the License.  You may obtain a copy of the License at   *
 *                                                              *
 *   http://www.apache.org/licenses/LICENSE-2.0                 *
 *                                                              *
 * Unless required by applicable law or agreed to in writing,   *
 * software distributed under the License is distributed on an  *
 * "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY       *
 * KIND, either express or implied.  See the License for the    *
 * specific language governing permissions and limitations      *
 * under the License.                                           *
 ****************************************************************/

package org.apache.james.jmap.json

import net.javacrumbs.jsonunit.assertj.JsonAssertions.assertThatJson
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec
import play.api.libs.json.{JsArray, JsError, JsPath, Json, JsonValidationError}

class JsErrorSerializationTest extends AnyWordSpec with Matchers {
  "Serialize JsError" should {
    "succeed " in {
      val errors: JsError = JsError(Seq(
        (
          JsPath.\("name"),
          Seq(JsonValidationError("validate.error.expected.jsstring"), JsonValidationError("error.maxLength"))
        ),
        (
          JsPath.\("id"),
          Seq(JsonValidationError("error.path.missing"))
        )))

      val expectedJson: String =
        """
          |{
          |  "errors": [
          |    {
          |      "path": "obj.name",
          |      "messages": ["validate.error.expected.jsstring", "error.maxLength"]
          |    },
          |    {
          |      "path": "obj.id",
          |      "messages": ["error.path.missing"]
          |    }
          |  ]
          |}
          |""".stripMargin

      assertThatJson(Json.stringify(ResponseSerializer.serialize(errors))).isEqualTo(expectedJson)
    }

    "keep the Scala representation of a few errors when reported unserialized" in {
      val errors = List((JsPath, List(JsonValidationError("Missing @type field on a webSocket inbound message"))))

      ResponseSerializer.asUnserializedException(errors).getMessage should be(errors.toString())
    }

    "report only the first errors when reported unserialized" in {
      val errors = (0 until 100000).map(index => (JsPath(index), Seq(JsonValidationError("error.expected.jsstring" * 10))))

      ResponseSerializer.asUnserializedException(errors).getMessage.length should be <= 16 * 1024
    }

    "report only the first errors of a large JsError" in {
      val errors: JsError = JsError((0 until 100000).map(index => (JsPath(index), Seq(JsonValidationError("error.expected.jsstring")))))
      val start = System.nanoTime()

      val serialized = ResponseSerializer.serialize(errors)

      java.time.Duration.ofNanos(System.nanoTime() - start).toSeconds should be < 5L
      (serialized \ "errors").as[JsArray].value.size should be(100)
      (serialized \ "errors" \ 0 \ "path").as[String] should be("obj[0]")
    }
  }
}
