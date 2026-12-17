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

package org.apache.james.jmap.method

import org.apache.james.jmap.core.{ClientId, Id, ServerId}
import org.apache.james.jmap.method.SetTargetResolver.{ConflictingUpdateTargetsException, TargetKeys, TargetResolution, UnresolvedReferenceException}
import org.apache.james.jmap.routes.ProcessingContext
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.SoftAssertions.assertSoftly
import org.junit.jupiter.api.Test

class SetTargetResolverTest {
  private def id(value: String): Id.Id = Id.validate(value).toOption.get

  private val keys: TargetKeys[String] = TargetKeys("widget", identity, _.value.value)
  private val context = ProcessingContext(Map(ClientId(id("x")) -> ServerId(id("previous"))), Map.empty)

  @Test
  def updatesShouldReportAResolvedTargetUnderItsServerId(): Unit = {
    val results = SetTargetResolver.updates(Seq("#x" -> "patch"), keys, context)

    assertThat(results).isEqualTo(Seq(TargetResolution("previous", Right(ServerId(id("previous")) -> "patch"))))
  }

  @Test
  def updatesShouldUseTheSuppliedContext(): Unit = {
    val contextAfterCreate = context.recordCreatedId(ClientId(id("x")), ServerId(id("created")))

    val results = SetTargetResolver.updates(Seq("#x" -> "patch"), keys, contextAfterCreate)

    assertThat(results).isEqualTo(Seq(TargetResolution("created", Right(ServerId(id("created")) -> "patch"))))
  }

  @Test
  def updatesShouldReportAnUnresolvedTargetUnderItsOriginalKey(): Unit = {
    val results = SetTargetResolver.updates(Seq("#missing" -> "patch"), keys, context)

    results match {
      case Seq(TargetResolution("#missing", Left(error))) =>
        assertThat(error).isEqualTo(UnresolvedReferenceException("widget", "#missing",
          "no successful creation is recorded for creation ID 'missing'"))
        assertThat(error).hasMessage("Unable to resolve widget reference '#missing': no successful creation is recorded for creation ID 'missing'")
      case other => throw new AssertionError(s"Expected one unresolved update, got $other")
    }
  }

  @Test
  def updatesShouldIsolateAConflictToTheSharedServerId(): Unit = {
    val results = SetTargetResolver.updates(Seq("#x" -> "aliased", "previous" -> "literal", "other" -> "independent"), keys, context)

    results.sortBy(_.errorKey) match {
      case Seq(independent, TargetResolution("previous", Left(conflict))) =>
        assertSoftly(softly => {
          softly.assertThat(independent).isEqualTo(TargetResolution("other", Right(ServerId(id("other")) -> "independent")))
          softly.assertThat(conflict).isExactlyInstanceOf(classOf[ConflictingUpdateTargetsException])
            .hasMessage("Multiple update keys resolve to the same widget: '#x', 'previous'")
        })
      case other => throw new AssertionError(s"Expected one conflict and one independent update, got $other")
    }
  }

  @Test
  def destroysShouldReportTargetsResolvingToTheSameServerIdOnce(): Unit = {
    val results = SetTargetResolver.destroys(Seq("#x", "previous", "#x", "#missing", "#missing"), keys, context)

    results match {
      case Seq(resolved, TargetResolution("#missing", Left(error))) =>
        assertSoftly(softly => {
          softly.assertThat(resolved).isEqualTo(TargetResolution("previous", Right(ServerId(id("previous")))))
          softly.assertThat(error).isInstanceOf(classOf[UnresolvedReferenceException])
        })
      case other => throw new AssertionError(s"Expected one resolved and one unresolved destroy, got $other")
    }
  }

  @Test
  def destroysShouldFallBackToThePreviousMappingWhenTheReplacementWasNotRecorded(): Unit = {
    val contextAfterFailedCreate = context

    val results = SetTargetResolver.destroys(Seq("#x"), keys, contextAfterFailedCreate)

    assertThat(results).isEqualTo(Seq(TargetResolution("previous", Right(ServerId(id("previous"))))))
  }

  @Test
  def conflictingUpdateTargetsShouldSkipKeysALocalCreateMayReplace(): Unit = {
    val result = SetTargetResolver.conflictingUpdateTargets(Seq("#x", "previous"), Set(ClientId(id("x"))), keys, context)

    assertThat(result).isEqualTo(Right(()))
  }

  @Test
  def conflictingUpdateTargetsShouldRejectKnownConflicts(): Unit = {
    val result = SetTargetResolver.conflictingUpdateTargets(Seq("#x", "previous"), Set.empty, keys, context)

    result match {
      case Left(error) => assertThat(error).hasMessage("Multiple update keys resolve to the same widget: '#x', 'previous'")
      case Right(_) => throw new AssertionError("Expected '#x' and 'previous' to conflict")
    }
  }
}
