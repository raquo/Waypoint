package com.raquo.waypoint

import scala.scalajs.js
import scala.scalajs.js.JSON
import scala.scalajs.js.annotation.JSName
import scala.util.{Failure, Success, Try}

/**
  * @param serializePage       - encode page into a string that Waypoint saves in the history entry's state.
  *                              Return any string here (JSON string is ok)
  *                              - This is called any time you trigger navigation to a page.
  *                              - Return an empty string to save only the history index for this page.
  *                              - If this throws, the router reports the error, and also saves only the index.
  *                              - Either way, when the user goes Back / Forward to this page's history entry,
  *                                the router gets the page from the entry's URL.
  *
  * @param deserializePage     - parse the result of [[serializePage]] back into a page.
  *                              This is called when user navigates using browser back / forward buttons and we load
  *                              history state.
  *                              If this throws, the router gets the page from the current URL instead (using your
  *                              routes and `routeFallback`), and reports the error via Airstream's unhandled errors.
  *
  */
class HistoryCodec[BasePage](
  serializePage: BasePage => String,
  deserializePage: String => BasePage,
) {

  /** History state with our index and page: `{waypoint: {index, page}}`. It's always a new
    * object, with only our [[HistoryCodec.waypointKey]] field. Waypoint replaces any other state
    * that the entry had.
    *
    * If [[serializePage]] returns an empty string (or `null`), saves only the index (see [[encodeIndexOnly]]).
    * If it throws, this throws too.
    */
  def encodeState(
    navigationIndex: Int,
    page: BasePage
  ): HistoryCodec.State = {
    val pageStr = serializePage(page)
    HistoryCodec.newState(
      navigationIndex = navigationIndex,
      pageStr = if (pageStr == null || pageStr.isEmpty) null else pageStr
    )
  }

  /** History state with our index, but no page (`page: null`). The router saves this when
    * `serializePage` throws. It's the same as what [[encodeState]] returns when `serializePage`
    * returns an empty string.
    */
  def encodeIndexOnly(navigationIndex: Int): HistoryCodec.State = {
    HistoryCodec.newState(navigationIndex, pageStr = null)
  }

  /** Decodes a History API state into our index and page. Never throws.
    *
    * Returns `(maybeIndex, maybePage)`:
    *  - `maybeIndex`:
    *    - `Some(index)` if the state has our field with a valid index, including when we saved
    *      no page, or the page fails to decode.
    *    - `None` otherwise: the state is null, a string (saved by Waypoint v10.0.0-M7 or older),
    *      other code's state without our field, or our field is broken.
    *  - `maybePage`:
    *    - `None` if the state has no page of ours: it is null, we saved only the index, or it is
    *      other code's state without our field (anything other than a string).
    *    - `Some(Success(page))` if [[deserializePage]] decoded the page. A string state is
    *      decoded as a whole: Waypoint v10.0.0-M7 and older saved just the serialized page.
    *    - `Some(Failure(error))` if [[deserializePage]] threw, or our field is broken: it's not
    *      an object, its index is missing or not a whole number, or its page is not a string.
    *      The error is a [[HistoryCodec.invalidStateException]].
    */
  def decodeState(state: Any): (Option[Int], Option[Try[BasePage]]) = {
    state match {
      case null =>
        (None, None)
      case pageStr: String =>
        // Waypoint v10.0.0-M7 and older saved just the serialized page, so we pass the whole
        // string to `deserializePage`. The string might also come from other code that calls
        // `history.pushState`. Then `deserializePage` will most likely throw, and we return
        // that error.
        (None, Some(deserializeState(state, pageStr)))
      case _ =>
        HistoryCodec.waypointField(state) match {
          case None =>
            // Not our state, e.g. other code's own object. Nothing of ours to decode.
            (None, None)
          case Some(waypointValue) =>
            (for {
              fields <- HistoryCodec.objectFields(waypointValue)
              index <- HistoryCodec.indexFromWaypointFields(fields)
            } yield {
              (Some(index), decodePage(state, fields))
            }).getOrElse(
              // Our field is not an object, or it has no valid index.
              (None, Some(Failure(HistoryCodec.invalidStateException(state, cause = null))))
            )
        }
    }
  }

  /** Decodes the page from our fields in `state`. `None` if we saved only the index. */
  private def decodePage(state: Any, fields: js.Dictionary[js.Any]): Option[Try[BasePage]] = {
    (fields.get(HistoryCodec.pageKey): Option[Any]) match {
      case None | Some(null) | Some(()) =>
        None // Only the index was saved, see `encodeIndexOnly`.
      case Some(pageStr: String) =>
        Some(deserializeState(state, pageStr))
      case Some(_) =>
        Some(Failure(HistoryCodec.invalidStateException(state, cause = null)))
    }
  }

  private def deserializeState(state: Any, pageStr: String): Try[BasePage] = {
    Try(deserializePage(pageStr)) match {
      case success: Success[BasePage] =>
        success
      case Failure(err) =>
        Failure(HistoryCodec.invalidStateException(state, cause = err))
    }
  }

  /** Reads only our index from a History API state, never the page.
    *
    * Unlike [[decodeState]], this does not call [[deserializePage]], so it's cheap,
    * and there are no errors to report. Returns `None` if the state has no valid index of ours.
    */
  def decodeIndex(state: Any): Option[Int] = {
    HistoryCodec
      .waypointField(state)
      .flatMap(HistoryCodec.objectFields)
      .flatMap(HistoryCodec.indexFromWaypointFields)
  }
}

object HistoryCodec {

  // -- Types --

  // JS names of the fields in [[State]] and [[WaypointState]]. We write the fields through those
  // classes, and read them by these names, so `@JSName` makes sure that both use the same names.
  // These must stay `final val`s without a type, so that they're constants, as `@JSName` needs.

  /** The field of `history.state` where Waypoint keeps its data: `{waypoint: {index, page}}`. */
  final private val waypointKey = "waypoint"

  final private val indexKey = "index"

  final private val pageKey = "page"

  /** Waypoint's History API state: `{waypoint: {index, page}}`. See [[HistoryCodec.encodeState]].
    *
    * We only use this class to write the state. When we read `history.state`, we check every
    * field, because the state might not be ours, or it might be broken.
    */
  final class State private[HistoryCodec] (data: WaypointState) extends js.Object {

    @JSName(waypointKey)
    val waypoint: WaypointState = data
  }

  /** The value of the `waypoint` field in [[State]]. */
  final class WaypointState private[HistoryCodec] (
    navigationIndex: Int,
    pageValue: String
  ) extends js.Object {

    /** Sequential index of the history entry, which tells the router Back from Forward. */
    @JSName(indexKey)
    val index: Int = navigationIndex

    /** The result of `serializePage`, or `null` if we saved only the index. */
    @JSName(pageKey)
    val page: String = pageValue
  }

  // -- Helpers --

  /** Returns a Some(js.Dictionary) of the fields in `value`, if it's a JS object,
    * or `None` if it's anything else: null, a string, a number, etc.
    */
  private def objectFields(value: Any): Option[js.Dictionary[js.Any]] = {
    if (value != null && js.typeOf(value) == "object") {
      Some(value.asInstanceOf[js.Dictionary[js.Any]]) // Safe in Scala.js
    } else {
      None
    }
  }

  /** The untyped value of our field in `state`, if it has our field.
    *
    * Result is not null, but callers still need to check that its shape is as expected.
    */
  private def waypointField(state: Any): Option[js.Any] = {
    objectFields(state).flatMap(_.get(waypointKey))
  }

  private def indexFromWaypointFields(fields: js.Dictionary[js.Any]): Option[Int] = {
    fields.get(indexKey).flatMap { value =>
      (value: Any) match {
        case index: Int =>
          // In Scala.js, this matches a JS number only if it's a whole number in the Int range.
          Some(index)
        case _ =>
          None
      }
    }
  }

  /** `{waypoint: {index, page}}` */
  private def newState(navigationIndex: Int, pageStr: String): State = {
    new State(new WaypointState(navigationIndex, pageStr))
  }

  /** History State can be any serializable JS value. Could be a string, a plain object, etc.
    * Waypoint itself saves `{waypoint: {index, page}}`, where `page` is the result of
    * `serializePage`, or null.
    *
    * Built when a non-null history state can not be decoded into a page. The router reports this
    * error via Airstream's unhandled errors, and gets the page from the URL instead.
    *
    * @param cause the error that `deserializePage` threw, if any
    */
  def invalidStateException(state: Any, cause: Throwable): WaypointException = {
    // `JSON.stringify` throws if the state has a loop (an object that contains itself)
    // or a BigInt. User-supplied history state can potentially have both,
    // and `decodeState` must not throw.
    val stateStr =
      Try(JSON.stringify(state.asInstanceOf[js.Any], null))
        .getOrElse(String.valueOf(state))
    new WaypointException(
      message = "Unable to deserialize history state: " + stateStr,
      cause = cause
    )
  }
}
