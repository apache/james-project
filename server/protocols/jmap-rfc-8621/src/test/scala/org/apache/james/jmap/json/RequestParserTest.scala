/****************************************************************
 * Licensed to the Apache Software Foundation (ASF) under one   *
 * or more contributor license agreements.  See the NOTICE file *
 * distributed with this work for additional information        *
 * regarding copyright ownership.  The ASF licenses this file   *
 * to you under the Apache License, Version 2.0 (the            *
 * "License"); you may not use this file except in compliance   *
 * with the License.  You may obtain a copy of the License at   *
 *                                                              *
 * http://www.apache.org/licenses/LICENSE-2.0                   *
 *                                                              *
 * Unless required by applicable law or agreed to in writing,   *
 * software distributed under the License is distributed on an  *
 * "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY       *
 * KIND, either express or implied.  See the License for the    *
 * specific language governing permissions and limitations      *
 * under the License.                                           *
 ****************************************************************/
package org.apache.james.jmap.json

import java.nio.charset.StandardCharsets.{ISO_8859_1, UTF_8}

import com.fasterxml.jackson.core.JsonParseException
import org.apache.james.jmap.routes.TooManyTokensInRequest
import org.scalatest.matchers.should.Matchers
import org.scalatest.prop.TableDrivenPropertyChecks
import org.scalatest.wordspec.AnyWordSpec
import play.api.libs.json.{JsString, JsValue, Json}

import scala.util.Try

class RequestParserTest extends AnyWordSpec with Matchers with TableDrivenPropertyChecks {
  private val MAX_TOKENS: Int = 100

  private val parser: RequestParser = new RequestParser(MAX_TOKENS)

  // The error rather than its instance, whose message holds the reference of the parsed input
  private def resultOf(parsing: => JsValue): Either[Class[_], JsValue] = Try(parsing).toEither.left.map(_.getClass)

  "RequestParser" should {
    "give the same result as Json.parse" in {
      forAll(Table("json",
        """{"a":[1,true,false,null,"b",{"c":{}}],"d":[]}""",
        """{"a":1,"b":2,"a":3}""",
        "[0, -0, 0.0, -0.0, 1.10, 1E3, 1e-3, 12345678901234567890123456789.123456789, 1e300, 1e6000, 1e-6000, 1e6200, 1e99999]",
        "[1e6000]",
        "[1e7000]",
        "1" * 300,
        "1" * 400,
        "1" * 1001,
        """["é", "\u00e9", "\ud83d\ude00", "😀", "\ud83d", "\u0000", "\n"]""",
        "{\"é\":1,\"\\u00e9\":2}",
        """{"a":1} trailing""",
        """{"a":1} {"b":2}""",
        "null",
        "\"a\"",
        "",
        "  ",
        "{",
        "[1,]",
        "{a:1}",
        "not json")) { json =>
        resultOf(parser.parse(json.getBytes(UTF_8))) should equal(resultOf(Json.parse(json.getBytes(UTF_8))))
        resultOf(parser.parse(json)) should equal(resultOf(Json.parse(json)))
      }
    }

    "reject the bytes that are not valid UTF-8 as Json.parse" in {
      forAll(Table("bytes",
        """{"a":"café x"}""".getBytes(ISO_8859_1),
        """{"café x":1}""".getBytes(ISO_8859_1),
        """{"a":"café"}""".getBytes(UTF_8).filter(_ != 0xA9.toByte))) { bytes =>
        resultOf(parser.parse(bytes)) should equal(Left(classOf[JsonParseException]))
        resultOf(Json.parse(bytes)) should equal(Left(classOf[JsonParseException]))
      }
    }

    "accept a byte order mark as Json.parse" in {
      val bytes = "\uFEFF{\"a\":1}".getBytes(UTF_8)

      resultOf(parser.parse(bytes)) should equal(resultOf(Json.parse(bytes)))
    }

    "fail as Json.parse on a too deep document" in {
      val json = "[" * 1001

      resultOf(new RequestParser(10000).parse(json)) should equal(resultOf(Json.parse(json)))
      resultOf(new RequestParser(10000).parse(json.getBytes(UTF_8))) should equal(resultOf(Json.parse(json)))
    }

    "accept the maximum number of tokens" in {
      val json = (1 to MAX_TOKENS - 2).mkString("[", ",", "]")

      parser.parse(json) should equal(Json.parse(json))
      parser.parse(json.getBytes(UTF_8)) should equal(Json.parse(json))
    }

    "reject more tokens" in {
      val json = (1 to MAX_TOKENS - 1).mkString("[", ",", "]")

      a[TooManyTokensInRequest] should be thrownBy parser.parse(json)
      a[TooManyTokensInRequest] should be thrownBy parser.parse(json.getBytes(UTF_8))
    }

    "accept a string of the maximum size of a request" in {
      val value = "a" * 9999998

      parser.parse(s"\"$value\"".getBytes(UTF_8)) should equal(JsString(value))
    }
  }
}
