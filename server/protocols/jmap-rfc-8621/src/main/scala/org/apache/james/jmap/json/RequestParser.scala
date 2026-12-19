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

import java.nio.ByteBuffer
import java.nio.charset.{CharacterCodingException, StandardCharsets}

import com.fasterxml.jackson.core.exc.StreamConstraintsException
import com.fasterxml.jackson.core.{JsonFactory, JsonFactoryBuilder, JsonParseException, JsonParser, StreamReadConstraints}
import com.fasterxml.jackson.databind.ObjectMapper
import org.apache.james.jmap.routes.TooManyTokensInRequest
import play.api.libs.json.jackson.PlayJsonMapperModule
import play.api.libs.json.{JsValue, JsonConfig}

/**
 * Same as [[play.api.libs.json.Json.parse]], limiting the number of tokens: field names, strings, numbers, booleans, nulls,
 * and the start and end of objects and arrays. Play does not allow to configure the constraints of its own parser.
 */
class RequestParser(maxTokens: Int) {
  private val mapper: ObjectMapper = new ObjectMapper(new JsonFactoryBuilder()
    .streamReadConstraints(StreamReadConstraints.builder()
      .maxTokenCount(maxTokens)
      .build())
    // Most field names of large requests are ids: looking for the ones already read costs more than it saves
    .disable(JsonFactory.Feature.CANONICALIZE_FIELD_NAMES)
    .disable(JsonFactory.Feature.INTERN_FIELD_NAMES)
    .build())
    .registerModule(new PlayJsonMapperModule(JsonConfig.settings))

  def parse(input: Array[Byte]): JsValue = parse(decode(input))

  // Without CANONICALIZE_FIELD_NAMES, Jackson replaces the malformed bytes instead of rejecting them
  private def decode(input: Array[Byte]): String =
    try {
      StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(input)).toString
        // Byte order mark, which Jackson only skips when it reads bytes
        .stripPrefix("\uFEFF")
    } catch {
      case e: CharacterCodingException => throw new JsonParseException(null, "Invalid UTF-8", e)
    }

  private def parse(input: String): JsValue = {
    val parser: JsonParser = mapper.getFactory.createParser(input)
    try {
      mapper.readValue(parser, classOf[JsValue])
    } catch {
      case _: StreamConstraintsException if parser.currentTokenCount() > maxTokens => throw TooManyTokensInRequest(maxTokens)
    } finally {
      parser.close()
    }
  }
}
