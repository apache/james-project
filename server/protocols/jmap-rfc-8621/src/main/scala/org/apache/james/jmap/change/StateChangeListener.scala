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

package org.apache.james.jmap.change

import org.apache.james.events.Event
import org.apache.james.events.EventListener.ReactiveEventListener
import org.apache.james.jmap.api.model.TypeName
import org.apache.james.jmap.core.OutboundMessage
import org.reactivestreams.Publisher
import reactor.core.publisher.Sinks
import reactor.core.publisher.Sinks.EmitResult
import reactor.core.scala.publisher.SMono

object StateChangeListener {
  // A unicast sink buffers until it is subscribed: once full, it reports the lack of subscriber
  def isOverflow(result: EmitResult): Boolean =
    result == EmitResult.FAIL_OVERFLOW || result == EmitResult.FAIL_ZERO_SUBSCRIBER
}

/**
 * @param onOverflow called when the sink is bounded and full: its consumer is too slow, or gone
 */
case class StateChangeListener(types: Set[TypeName], sink: Sinks.Many[OutboundMessage], onOverflow: () => Unit = () => ()) extends ReactiveEventListener {
  override def reactiveEvent(event: Event): Publisher[Void] =
    event match {
      case stateChangeEvent: StateChangeEvent =>
        SMono.fromCallable(() =>
          stateChangeEvent.asStateChange.filter(types)
            .foreach(emit))
          .asJava().`then`()
      case _ => SMono.empty
    }

  private def emit(message: OutboundMessage): Unit =
    sink.synchronized {
      sink.tryEmitNext(message)
    } match {
      case result if StateChangeListener.isOverflow(result) => onOverflow()
      case result@EmitResult.FAIL_NON_SERIALIZED => result.orThrow()
      // The connection is over
      case _ => ()
    }

  override def isHandling(event: Event): Boolean = event match {
    case _: StateChangeEvent => true
    case _ => false
  }
}
