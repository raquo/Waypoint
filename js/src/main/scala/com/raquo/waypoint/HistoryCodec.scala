package com.raquo.waypoint

import scala.scalajs.js
import scala.scalajs.js.JSON
import scala.util.Try

/**
  * @param serializePage       - encode page into a History API state record. Return any string here (JSON string is ok)
  *                              This is called any time you trigger navigation to a page.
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

  /** (rawHistoryApiState -> Option(navigationIndex, page)
    *
    * Returns `None` when the state is not one Waypoint can decode: it is not our `index|data`
    * string, or [[deserializePage]] throws on the `data`. This never throws. The caller then
    * recovers the page from the URL (see [[Router.handlePopState]]); a non-null state that fails
    * to decode is separately reported via Airstream's unhandled errors as a monitoring signal.
    */
  def decodeState(state: Any): Option[(Int, BasePage)] = {
    (state: Any) match {
      case stateStr: String =>
        decodeIndex(stateStr).flatMap { idx =>
          val separatorIndex = stateStr.indexOf('|')
          Try(deserializePage(stateStr.substring(separatorIndex + 1))).toOption.map(idx -> _)
        }
      case _ =>
        None
    }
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
    */
  def invalidStateException(state: Any): WaypointException = {
    // @TODO `null` is needed to work around https://github.com/lampepfl/dotty/issues/11943, drop it later
    new WaypointException("Unable to deserialize history state: " + JSON.stringify(state.asInstanceOf[js.Any], null))
  }
}
