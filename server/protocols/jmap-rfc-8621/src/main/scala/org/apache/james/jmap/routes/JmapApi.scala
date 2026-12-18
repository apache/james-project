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
package org.apache.james.jmap.routes

import jakarta.inject.Inject
import org.apache.james.jmap.core.CapabilityIdentifier.CapabilityIdentifier
import org.apache.james.jmap.core.Invocation.MethodName
import org.apache.james.jmap.core.{CapabilityFactory, ErrorCode, Invocation, JmapRfc8621Configuration, MaxCallsInRequest, MissingCapabilityException, RequestObject, ResponseObject}
import org.apache.james.jmap.json.SharedHashCodes
import org.apache.james.jmap.method.{DeferredCreationReferences, IdArguments, InvocationWithContext, Method}
import org.apache.james.mailbox.MailboxSession
import org.slf4j.{Logger, LoggerFactory}
import play.api.libs.json.{JsArray, JsObject}
import reactor.core.publisher.Flux
import reactor.core.scala.publisher.{SFlux, SMono}

import scala.jdk.CollectionConverters._

object JMAPApi {
  val LOGGER: Logger = LoggerFactory.getLogger(classOf[JMAPApi])

  /**
   * The most levels of nested objects and arrays accepted in the arguments of a method call, the arguments being the first
   * one. Each level of an Email/query filter uses two of them.
   */
  val MAX_ARGUMENTS_DEPTH: Int = 64
}

class JMAPApi (methods: Set[Method], defaultCapabilities: Set[CapabilityIdentifier], configuration: JmapRfc8621Configuration) {
  private val methodsByName: Map[MethodName, Method] = methods.map(method => method.methodName -> method).toMap

  @Inject
  def this(javaMethods: java.util.Set[Method], supportedCapabilities: java.util.Set[CapabilityFactory], configuration: JmapRfc8621Configuration) = {
    this(javaMethods.asScala.toSet, supportedCapabilities.asScala.map(x => x.id()).toSet, configuration)
  }

  def process(requestObject: RequestObject,
              mailboxSession: MailboxSession): SMono[ResponseObject] = {
    val initialCreationIds = requestObject.createdIds.map(_.value).getOrElse(Map.empty)
    val initialContext = ProcessingContext(initialCreationIds, Map.empty)
    val capabilities: Set[CapabilityIdentifier] = requestObject.using

    val validatedRequestObject = for {
      _ <- validateCapabilities(requestObject)
      _ <- validateMaxCalls(requestObject)
    } yield {
      processSequentiallyAndUpdateContext(requestObject, mailboxSession, initialContext, capabilities)
        .map { responses =>
          val finalContext = responses.lastOption.map(_.processingContext).getOrElse(initialContext)
          val responseCreatedIds = requestObject.createdIds.map(_ => finalContext.createdIds)
          ResponseObject(configuration.sessionState, responses.map(_.invocation), responseCreatedIds)
        }
    }
    validatedRequestObject.fold(e => SMono.error(e), obj => obj)
  }

  private def validateCapabilities(requestObject: RequestObject): Either[Exception, RequestObject] = {
    val unsupportedCapabilities = requestObject.using -- defaultCapabilities
    if (unsupportedCapabilities.nonEmpty) {
      Left(UnsupportedCapabilitiesException(unsupportedCapabilities))
    } else {
      Right(requestObject)
    }
  }

  private def validateMaxCalls(requestObject: RequestObject): Either[Exception, RequestObject] =
    if (requestObject.methodCalls.length > MaxCallsInRequest.DEFAULT) {
      Left(TooManyCallsInRequest(requestObject))
    } else {
      Right(requestObject)
    }

  private def processSequentiallyAndUpdateContext(requestObject: RequestObject, mailboxSession: MailboxSession, processingContext: ProcessingContext, capabilities: Set[CapabilityIdentifier]): SMono[Seq[(InvocationWithContext)]] =
    SFlux.fromIterable(requestObject.methodCalls)
      .fold(List[SFlux[InvocationWithContext]]())((acc, elem) => {
        val lastProcessingContext: SMono[ProcessingContext] = acc.headOption
          .map(last => SMono.fromPublisher(Flux.from(last.map(_.processingContext)).last()))
          .getOrElse(SMono.just(processingContext))
        val invocation: SFlux[InvocationWithContext] = lastProcessingContext.flatMapMany(context => process(capabilities, mailboxSession, InvocationWithContext(elem, context)))
        invocation.cache() :: acc
      })
      .map(_.reverse)
      .flatMap(list => SFlux.fromIterable(list)
        .concatMap(e => e)
        .collectSeq())

  private def process(capabilities: Set[CapabilityIdentifier], mailboxSession: MailboxSession, invocation: InvocationWithContext) : SFlux[InvocationWithContext] = {
    val method = methodsByName.get(invocation.invocation.methodName)
    val idPaths = method.collect { case method: IdArguments => method.idPaths }.getOrElse(IdPaths.CONVENTIONAL)
    val context = invocation.processingContext
    // Deferred paths are computed on the expanded arguments, so that a `#update` result reference is deferred too.
    val resolution = validateArguments(invocation.invocation)
      .flatMap(context.resolveResultReferences)
      // Result references bring objects of the former responses
      .flatMap(validateArguments)
      .flatMap(expanded => {
        val deferredPaths = method
          .collect { case method: DeferredCreationReferences => method.deferredCreationReferencePaths(expanded.arguments, context) }
          .getOrElse(Set.empty)
        context.resolveCreationReferences(expanded, deferredPaths, idPaths)
      })

    SFlux.fromPublisher(
      resolution match {
        case Left(e @ (_: DuplicateArgumentException | _: AmbiguousArgumentException | _: TooDeepArgumentsException)) => SFlux.just[InvocationWithContext](InvocationWithContext(Invocation.error(
          errorCode = ErrorCode.InvalidArguments,
          description = e.message,
          methodCallId = invocation.invocation.methodCallId), invocation.processingContext))
        case Left(e: TooLargeArgumentsException) => SFlux.just[InvocationWithContext](InvocationWithContext(Invocation.error(
          errorCode = ErrorCode.RequestTooLarge,
          description = e.message,
          methodCallId = invocation.invocation.methodCallId), invocation.processingContext))
        case Left(e: InvalidResultReferenceException) => SFlux.just[InvocationWithContext](InvocationWithContext(Invocation.error(
          errorCode = ErrorCode.InvalidResultReference,
          description = s"Failed resolving back-reference: ${e.message}",
          methodCallId = invocation.invocation.methodCallId), invocation.processingContext))
        case Right(resolvedInvocation) => processMethodWithMatchName(capabilities, InvocationWithContext(resolvedInvocation, invocation.processingContext), mailboxSession)
          // An implicit response can fail after the method has already emitted successful creations.
          .scan(invocation) { (previous, response) =>
            val isErrorResponse = response.invocation.methodName == Invocation.ERROR_METHOD_NAME
            val withContext = if (isErrorResponse) {
              response.copy(processingContext = previous.processingContext)
            } else {
              response
            }
            withContext.recordInvocation
          }
          .skip(1)
      })
  }

  private def processMethodWithMatchName(capabilities: Set[CapabilityIdentifier], invocation: InvocationWithContext, mailboxSession: MailboxSession): SFlux[InvocationWithContext] =
    methodsByName.get(invocation.invocation.methodName)
      .map(method => validateCapabilities(capabilities, method.requiredCapabilities)
        .fold(e => SFlux.just(InvocationWithContext(Invocation.error(ErrorCode.UnknownMethod, e.description, invocation.invocation.methodCallId), invocation.processingContext)),
          _ => validateSetObjectCount(invocation.invocation)
            .fold(e => SFlux.just(InvocationWithContext(Invocation.error(ErrorCode.RequestTooLarge, e, invocation.invocation.methodCallId), invocation.processingContext)),
              _ => SFlux.fromPublisher(method.process(capabilities, invocation, mailboxSession)))))
      .getOrElse(SFlux.just(InvocationWithContext(Invocation.error(ErrorCode.UnknownMethod, invocation.invocation.methodCallId), invocation.processingContext)))
      .onErrorResume(throwable => SMono.just(InvocationWithContext(Invocation.error(ErrorCode.ServerFail, throwable.getMessage, invocation.invocation.methodCallId), invocation.processingContext)))

  // The depth is checked first: the arguments are then read recursively
  private def validateArguments(invocation: Invocation): Either[ArgumentResolutionError, Invocation] =
    if (JsonSize.isDeeperThan(invocation.arguments.value, JMAPApi.MAX_ARGUMENTS_DEPTH)) {
      Left(TooDeepArgumentsException(JMAPApi.MAX_ARGUMENTS_DEPTH))
    } else {
      validateKeys(invocation)
    }

  private def validateKeys(invocation: Invocation): Either[ArgumentResolutionError, Invocation] =
    if (JsonSize.existsKeys(invocation.arguments.value)(keys => keys.size > configuration.maxKeysInObject || SharedHashCodes.areTooMany(keys))) {
      // The error on the number of objects of a /set call is more precise
      Left(TooLargeArgumentsException(validateSetObjectCount(invocation).left.getOrElse(
        s"An object of the arguments has more than ${configuration.maxKeysInObject} keys, or more than ${SharedHashCodes.MAX_KEYS_PER_HASH_CODE} keys sharing a hash code")))
    } else {
      Right(invocation)
    }

  // Counted before the arguments are read, so that the entries of an oversized /set or /copy call are not validated one by one
  private def validateSetObjectCount(invocation: Invocation): Either[String, Unit] = {
    val methodName = invocation.methodName.value.value
    if (methodName.endsWith("/set") || methodName.endsWith("/copy")) {
      val arguments = invocation.arguments.value
      // blobIds: the blobs to copy of Blob/copy
      val count = Seq("create", "update").flatMap(property => (arguments \ property).asOpt[JsObject]).map(_.value.size).sum +
        Seq("destroy", "blobIds").flatMap(property => (arguments \ property).asOpt[JsArray]).map(_.value.size).sum
      val maximum = configuration.maxObjectsInSet.value.value
      if (count > maximum) {
        Left(s"Too many items in a set request. Got $count items instead of maximum $maximum.")
      } else {
        Right((): Unit)
      }
    } else {
      Right((): Unit)
    }
  }

  private def validateCapabilities(capabilities: Set[CapabilityIdentifier], requiredCapabilities: Set[CapabilityIdentifier]): Either[MissingCapabilityException, Unit] = {
    val missingCapabilities = (requiredCapabilities -- capabilities) ++ configuration.disabledCapabilities.intersect(capabilities)
    if (missingCapabilities.nonEmpty) {
      Left(MissingCapabilityException(s"Missing capability(ies): ${missingCapabilities.mkString(", ")}"))
    } else {
      Right((): Unit)
    }
  }
}
