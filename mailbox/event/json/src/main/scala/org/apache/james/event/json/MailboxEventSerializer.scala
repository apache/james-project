/** **************************************************************
  * Licensed to the Apache Software Foundation (ASF) under one   *
  * or more contributor license agreements.  See the NOTICE file *
  * distributed with this work for additional information        *
  * regarding copyright ownership.  The ASF licenses this file   *
  * to you under the Apache License, Version 2.0 (the            *
  * "License"); you may not use this file except in compliance   *
  * with the License.  You may obtain a copy of the License at   *
  * *
  * http://www.apache.org/licenses/LICENSE-2.0                 *
  * *
  * Unless required by applicable law or agreed to in writing,   *
  * software distributed under the License is distributed on an  *
  * "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY       *
  * KIND, either express or implied.  See the License for the    *
  * specific language governing permissions and limitations      *
  * under the License.                                           *
  * ***************************************************************/

package org.apache.james.event.json

import java.io.StringWriter
import java.nio.charset.StandardCharsets
import java.util.{Collection => JavaCollection}

import com.fasterxml.jackson.core.util.ByteArrayBuilder
import com.fasterxml.jackson.core.{JsonFactory, JsonGenerator}
import com.fasterxml.jackson.databind.json.JsonMapper
import com.fasterxml.jackson.databind.{DeserializationFeature, JsonNode}
import jakarta.inject.Inject
import org.apache.james.events.{DeserializationResult, Event, EventSerializer, SerializationResult}
import org.apache.james.mailbox.model.{MailboxId, MessageId}
import org.apache.james.mailbox.quota.QuotaRootDeserializer

import scala.jdk.CollectionConverters._
import scala.util.Try

class MailboxEventSerializer @Inject()(mailboxIdFactory: MailboxId.Factory, messageIdFactory: MessageId.Factory, quotaRootDeserializer: QuotaRootDeserializer) extends EventSerializer {
  // Events use UIDs and usernames as field names, and Jackson copies its whole shared table of names for each new one it meets: do without it.
  private val jsonFactory: JsonFactory = JsonFactory.builder()
    .disable(JsonFactory.Feature.CANONICALIZE_FIELD_NAMES)
    .disable(JsonFactory.Feature.INTERN_FIELD_NAMES)
    .build()
  private val mapper: JsonMapper = JsonMapper.builder(jsonFactory)
    .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
    .build()
  private val reader: MailboxEventReader = new MailboxEventReader(mailboxIdFactory, messageIdFactory, quotaRootDeserializer)

  override def toJson(event: Event): SerializationResult = toJson(_.writeEvent(event))

  override def toJson(events: JavaCollection[Event]): SerializationResult = toJson(_.writeEvents(events))

  override def toJsonBytes(event: Event): SerializationResult = toJsonBytes(_.writeEvent(event))

  override def toJsonBytes(events: JavaCollection[Event]): SerializationResult = toJsonBytes(_.writeEvents(events))

  override def asEvent(serialized: String): DeserializationResult = asEvent(mapper.readTree(serialized), serialized)

  override def fromBytes(serialized: Array[Byte]): DeserializationResult = asEvent(mapper.readTree(serialized), asString(serialized))

  override def asEvents(serialized: String): DeserializationResult = asEvents(mapper.readTree(serialized), serialized)

  override def asEventsFromBytes(serialized: Array[Byte]): DeserializationResult = asEvents(mapper.readTree(serialized), asString(serialized))

  private def toJson(write: MailboxEventWriter => Unit): SerializationResult =
    try {
      val output = new StringWriter()
      generate(mapper.createGenerator(output), write)
      new SerializationResult.Success(output.toString)
    } catch {
      case exception: Exception => new SerializationResult.Failure(exception.getMessage)
    }

  private def toJsonBytes(write: MailboxEventWriter => Unit): SerializationResult =
    try {
      val output = new ByteArrayBuilder()
      generate(mapper.createGenerator(output), write)
      new SerializationResult.SuccessBytes(output.toByteArray)
    } catch {
      case exception: Exception => new SerializationResult.Failure(exception.getMessage)
    }

  private def generate(generator: JsonGenerator, write: MailboxEventWriter => Unit): Unit =
    try {
      write(new MailboxEventWriter(generator))
    } finally {
      generator.close()
    }

  private def asEvent(json: => JsonNode, serialized: => String): DeserializationResult =
    Try[DeserializationResult](new DeserializationResult.Success(reader.readEvent(json)))
      .getOrElse(new DeserializationResult.Failure(s"Could not deserialize event: $serialized"))

  private def asEvents(json: => JsonNode, serialized: => String): DeserializationResult =
    Try[DeserializationResult](new DeserializationResult.SuccessList(reader.readEvents(json).asJava))
      .getOrElse(new DeserializationResult.Failure(s"Could not deserialize events: $serialized"))

  private def asString(serialized: Array[Byte]): String = new String(serialized, StandardCharsets.UTF_8)
}
