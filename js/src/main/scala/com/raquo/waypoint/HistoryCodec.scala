package com.raquo.waypoint

import scala.scalajs.js
import scala.scalajs.js.JSON
import scala.util.{Failure, Success, Try}

/**
  * @param serializePage       - encode page into a History API state record. Return any string here (JSON string is ok)
  *                              - This is called any time you trigger navigation to a page.
  *                              - Return an empty string to save only the history index for this page.
  *                              - If this throws, the router reports the error, and also saves only the index.
  *                              - Either way, when the user goes Back / Forward to this page's history entry,
  *                                the router gets the page from the entry's URL.
  *
  * @param deserializePage     - parse the result of [[serializePage]] back into a page.
  *                              This is called when user navigates using browser back / forward buttons and we load
  *                              history state.
  *                              If this throws, the entry is treated as undecodable: the router recovers the page
  *                              from the current URL (via its routes / `routeFallback`) and reports the failure via
  *                              Airstream's unhandled errors. See [[Router.handlePopState]].
  *
  */
class HistoryCodec[BasePage](
  serializePage: BasePage => String,
  deserializePage: String => BasePage,
) {

  def encodeState(
    navigationIndex: Int,
    page: BasePage,
  ): String = {
    s"$navigationIndex|${serializePage(page)}"
  }

  /** Decodes a History API state into our index and page. Never throws.
    *
    * Returns `(maybeIndex, maybePage)`:
    *  - `maybeIndex`:
    *    - `Some(index)` if the state is our `index|page` string, including when the page state is
    *      empty (we saved only the index), or fails to decode.
    *    - `None` if the state is null, or is not ours: a string without our `index|` prefix
    *      (e.g. saved by Waypoint v9 or older), or not a string at all.
    *  - `maybePage`:
    *    - `None` if the state has no page: it is null, or we saved only the index
    *      (see [[encodeIndexOnly]]).
    *    - `Some(Success(page))` if [[deserializePage]] decoded the page. A string without our
    *      `index|` prefix is decoded as a whole, for migration compatibility with Waypoint v9
    *      and older, which saved just the page, without the index.
    *    - `Some(Failure(error))` if it could not: [[deserializePage]] threw, or the state is not
    *      a string. The error is a [[HistoryCodec.invalidStateException]].
    */
  def decodeState(state: Any): (Option[Int], Option[Try[BasePage]]) = {
    (state: Any) match {
      case null =>
        (None, None)
      case stateStr: String =>
        decodeIndex(stateStr) match {
          case Some(index) =>
            val pageStr = stateStr.substring(stateStr.indexOf('|') + 1)
            if (pageStr.isEmpty) {
              (Some(index), None) // Only the index was saved, see `encodeIndexOnly`.
            } else {
              (Some(index), Some(deserializeState(state, pageStr)))
            }
          case None =>
            // The string has no `index|` prefix. Waypoint v9 and older saved just the
            // serialized page like this, so we pass the whole string to `deserializePage`
            // to try and parse it without the index.
            // The string might also come from other code that calls `history.pushState`.
            // Then `deserializePage` will most likely throw, and we return that error.
            (None, Some(deserializeState(state, stateStr)))
        }
      case _ =>
        (None, Some(Failure(HistoryCodec.invalidStateException(state))))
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

  /** State with our index, but no page. The router saves this when `serializePage` throws.
    * It's the same as what [[encodeState]] returns when `serializePage` returns an empty string.
    */
  def encodeIndexOnly(navigationIndex: Int): String = {
    s"$navigationIndex|"
  }

  /** (rawHistoryApiState -> Option(navigationIndex)
    *
    * Reads only the index, never the page. Lets the router recognize the entry an undo
    * lands on, without running the app's deserialization — which must not throw here, as
    * the default [[HistoryCodec.throwOnInvalidState]] fallback otherwise would.
    */
  def decodeIndex(state: Any): Option[Int] = {
    (state: Any) match {
      case stateStr: String =>
        val separatorIndex = stateStr.indexOf('|')
        if (separatorIndex > 0) {
          stateStr.substring(0, separatorIndex).toIntOption
        } else {
          None
        }
      case _ =>
        None
    }
  }
}

object HistoryCodec {

  /** History State can be any serializable JS value. Could be a string, a plain object, etc.
    * Waypoint itself uses a "`index|data`" string, where `data` is the result of `serializePage`.
    *
    * Built when a non-null history state can not be decoded into a page. The router reports it via
    * Airstream's unhandled errors — a monitoring signal — while recovering from the URL; it is
    * never thrown as control flow.
    *
    * @param cause the error that `deserializePage` threw, if any
    */
  def invalidStateException(state: Any, cause: Throwable = null): WaypointException = {
    // @TODO `null` is needed to work around https://github.com/lampepfl/dotty/issues/11943, drop it later
    new WaypointException(
      "Unable to deserialize history state: " + JSON.stringify(state.asInstanceOf[js.Any], null),
      cause
    )
  }
}
