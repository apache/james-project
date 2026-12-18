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

package org.apache.james.jmap

import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter

import eu.timepit.refined.api.{RefType, Refined, Validate}
import org.apache.james.core.MailAddress
import org.apache.james.jmap.api.change.Limit
import org.apache.james.jmap.core.SetError.SetErrorDescription
import org.apache.james.jmap.core.{AccountId, Properties, SetError, UTCDate, UuidState}
import org.apache.james.jmap.mail.HasMoreChanges
import play.api.libs.json._

import scala.annotation.nowarn
import scala.collection.mutable
import scala.compiletime.{error, summonInline}
import scala.deriving.Mirror
import scala.util.{Failure, Success, Try}

package object json {
  private[json] val writesNull = Json.configured(JsonConfiguration(optionHandlers = OptionHandlers.WritesNull))

  implicit val jsObjectReads: Reads[JsObject] = {
    case o: JsObject => JsSuccess(o)
    case _ => JsError("Expecting a JsObject as a creation entry")
  }

  val mapMarkerReads: Reads[Boolean] = {
    case JsBoolean(true) => JsSuccess(true)
    case JsBoolean(false) => JsError("map marker value can only be true")
    case _ => JsError("Expecting mailboxId value to be a boolean")
  }

  /**
   * Same as [[Reads.mapReads]], reporting the same errors, without copying the errors accumulated so far for every
   * invalid entry: the cost stays proportional to the number of entries.
   */
  def accumulatingMapReads[K, V](keyReads: String => JsResult[K])(implicit valueReads: Reads[V]): Reads[Map[K, V]] = {
    case JsObject(entries) =>
      // Small maps can not hold too many collisions: they are built straight away
      val values: mutable.Builder[(K, V), Iterable[(K, V)]] =
        if (entries.size <= HashCollisions.MAX_COLLISIONS) Map.newBuilder[K, V] else Vector.newBuilder[(K, V)]
      val errors = List.newBuilder[(JsPath, scala.collection.Seq[JsonValidationError])]
      var hasErrors = false
      entries.foreach { case (key, value) =>
        valueReads.reads(value).flatMap(readValue => keyReads(key).map(readKey => readKey -> readValue)) match {
          case JsSuccess(entry, _) => values += entry
          case JsError(entryErrors) =>
            hasErrors = true
            errors ++= entryErrors.map { case (path, pathErrors) => (JsPath \ key) ++ path -> pathErrors }
        }
      }
      if (hasErrors) {
        JsError(errors.result())
      } else {
        toMap(values.result())
      }
    case _ => JsError("error.expected.jsobject")
  }

  /** The map of the given entries, an error being returned when too many keys share a hash code, see [[HashCollisions]] */
  private def toMap[K, V](entries: Iterable[(K, V)]): JsResult[Map[K, V]] =
    if (HashCollisions.areTooMany(entries.view.map(_._1))) {
      JsError(HashCollisions.ERROR_MESSAGE)
    } else {
      JsSuccess(entries.toMap)
    }

  /**
   * Like the default [[Reads]] of collections, reporting the same errors, without copying the errors accumulated so far
   * for every invalid element: the cost stays proportional to the number of elements.
   */
  def accumulatingSeqReads[A](implicit elementReads: Reads[A]): Reads[Vector[A]] = {
    case JsArray(elements) =>
      val values = Vector.newBuilder[A]
      val errors = List.newBuilder[(JsPath, scala.collection.Seq[JsonValidationError])]
      var hasErrors = false
      elements.iterator.zipWithIndex.foreach { case (element, index) =>
        elementReads.reads(element) match {
          case JsSuccess(value, _) => values += value
          case JsError(elementErrors) =>
            hasErrors = true
            errors ++= elementErrors.map { case (path, pathErrors) => JsPath(index) ++ path -> pathErrors }
        }
      }
      if (hasErrors) JsError(errors.result()) else JsSuccess(values.result())
    case _ => JsError("error.expected.jsarray")
  }

  // Preferred over the play-json collection Reads by the serializers of this package, as defined in their lexical scope
  implicit def accumulatingListReads[A](implicit elementReads: Reads[A]): Reads[List[A]] = accumulatingSeqReads[A].map(_.toList)
  implicit def accumulatingImmutableSeqReads[A](implicit elementReads: Reads[A]): Reads[Seq[A]] = accumulatingSeqReads[A].map(values => values)
  implicit def accumulatingSetReads[A](implicit elementReads: Reads[A]): Reads[Set[A]] =
    json => accumulatingSeqReads[A].reads(json).flatMap(values =>
      if (HashCollisions.areTooMany(values)) {
        JsError(HashCollisions.ERROR_MESSAGE)
      } else {
        JsSuccess(values.toSet)
      })

  @nowarn
  def mapWrites[K, V](keyWriter: K => String, valueWriter: Writes[V]): OWrites[Map[K, V]] =
    (ids: Map[K, V]) => {
      ids.foldLeft(JsObject.empty)((jsObject, kv) => {
        val (key: K, value: V) = kv
        jsObject.+(keyWriter.apply(key), valueWriter.writes(value))
      })
    }

  // code copied from https://github.com/avdv/play-json-refined/blob/master/src/main/scala/de.cbley.refined.play.json/package.scala
  implicit def writeRefined[T, P, F[_, _]](
                                            implicit writesT: Writes[T],
                                            reftype: RefType[F]
                                          ): Writes[F[T, P]] = Writes(value => writesT.writes(reftype.unwrap(value)))

  // code copied from https://github.com/avdv/play-json-refined/blob/master/src/main/scala/de.cbley.refined.play.json/package.scala
  implicit def readRefined[T, P, F[_, _]](
                                           implicit readsT: Reads[T],
                                           reftype: RefType[F],
                                           validate: Validate[T, P]
                                         ): Reads[F[T, P]] =
    Reads(jsValue =>
      readsT.reads(jsValue).flatMap { valueT =>
        reftype.refine[P](valueT) match {
          case Right(valueP) => JsSuccess(valueP)
          case Left(error)   => JsError(error)
        }
      })

  private[json] implicit val UTCDateReads: Reads[UTCDate] = {
    case JsString(value) =>
      Try(UTCDate(ZonedDateTime.parse(value, DateTimeFormatter.ISO_DATE_TIME))) match {
        case Success(value) => JsSuccess(value)
        case Failure(e) => JsError(e.getMessage)
      }
    case _ => JsError("Expecting js string to represent UTC Date")
  }

  private[json] implicit val stateReads: Reads[UuidState] = valueReads[UuidState]
  private[json] implicit val accountIdWrites: Format[AccountId] = valueFormat[AccountId]
  private[json] implicit val propertiesFormat: Format[Properties] = valueFormat[Properties]
  private[json] implicit val setErrorDescriptionWrites: Writes[SetErrorDescription] = Json.valueWrites[SetErrorDescription]
  private[json] implicit val setErrorWrites: Writes[SetError] = Json.writes[SetError]
  private[json] implicit val mailAddressWrites: Writes[MailAddress] = mailAddress => JsString(mailAddress.asString)
  private[json] implicit val mailAddressReads: Reads[MailAddress] = {
    case JsString(value) => Try(new MailAddress(value))
      .fold(e => JsError(e.getMessage),
        mailAddress => JsSuccess(mailAddress))
    case _ => JsError("mail address needs to be represented with a JsString")
  }
  private val dateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ssX")
  private[json] implicit val utcDateWrites: Writes[UTCDate] = utcDate => JsString(utcDate.asUTC.format(dateTimeFormatter))
  private[json] implicit val hasMoreChangesWrites: Writes[HasMoreChanges] = Json.valueWrites[HasMoreChanges]
  private[json] implicit val limitReads: Reads[Limit] = {
    case JsNumber(underlying) if underlying > 0 => JsSuccess(Limit.of(underlying.intValue))
    case JsNumber(underlying) if underlying <= 0 => JsError("Expecting a positive integer as Limit")
    case _ => JsError("Expecting a number as Limit")
  }

  given stringRefined[P]: Conversion[String, String Refined P] = s => Refined.unsafeApply(s)
  given intRefined[P]: Conversion[Int, Int Refined P] = i => Refined.unsafeApply(i)
  given longRefined[P]: Conversion[Long, Long Refined P] = l => Refined.unsafeApply(l)

  // play-json Scala 3 artifact requires T <: AnyVal for `valueWrites[T]`/`valueReads[T]`/`valueFormat[T]`
  // (the 2.13 artifact accepted any single-field case class). These replacements derive the same
  // JSON representation (raw wrapped value) for any single-field case class, without needing AnyVal.
  private[json] inline def valueWrites[T <: Product](using m: Mirror.ProductOf[T]): Writes[T] =
    inline m match {
      case m: Mirror.ProductOf[T] { type MirroredElemTypes = h *: EmptyTuple } =>
        Writes(t => summonInline[Writes[h]].writes(t.productElement(0).asInstanceOf[h]))
      case _ => error("valueWrites expects a single-field case class")
    }

  private[json] inline def valueReads[T <: Product](using m: Mirror.ProductOf[T]): Reads[T] =
    inline m match {
      case m: Mirror.ProductOf[T] { type MirroredElemTypes = h *: EmptyTuple } =>
        Reads(js => summonInline[Reads[h]].reads(js).map(v => m.fromProduct(Tuple1(v))))
      case _ => error("valueReads expects a single-field case class")
    }

  private[json] inline def valueFormat[T <: Product](using m: Mirror.ProductOf[T]): Format[T] =
    Format(valueReads[T], valueWrites[T])
}
