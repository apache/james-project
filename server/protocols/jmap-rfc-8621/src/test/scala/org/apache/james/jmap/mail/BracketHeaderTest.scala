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
package org.apache.james.jmap.mail

import java.time.Duration

import org.junit.jupiter.api.Assertions.assertTimeoutPreemptively
import org.scalatest.matchers.should.Matchers
import org.scalatest.prop.TableDrivenPropertyChecks
import org.scalatest.wordspec.AnyWordSpec

class BracketHeaderTest extends AnyWordSpec with Matchers with TableDrivenPropertyChecks {
  "sanitize" should {
    "remove the brackets around the value" in {
      forAll(Table(("value", "expected"),
        ("", ""),
        ("a@b", "a@b"),
        ("<a@b>", "a@b"),
        ("<<a@b>>>", "a@b"),
        ("<a@b", "a@b"),
        ("a@b>", "a@b"),
        ("<a<b>c>", "a<b>c"),
        (">a<", ">a<"),
        ("<>", ""),
        ("<<<>>>", ""),
        ("<<", ""),
        (">>", ""),
        ("><", "><"),
        ("<><>", "><"),
        (" <a> ", " <a> "))) { (value, expected) =>
        BracketHeader.sanitize(value) should equal(expected)
      }
    }

    "not copy the value for each bracket" in {
      val brackets = 1024 * 1024

      assertTimeoutPreemptively(Duration.ofSeconds(30), () => BracketHeader.sanitize("<" * brackets + "a@b" + ">" * brackets)) should equal("a@b")
    }
  }
}
