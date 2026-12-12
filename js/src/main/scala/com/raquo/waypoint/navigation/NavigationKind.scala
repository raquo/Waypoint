package com.raquo.waypoint.navigation

sealed trait NavigationKind

object NavigationKind {

  /** This navigation request was initiated by Waypoint.
    * We do not update the URL or the browser history until we successfully process it.
    * If we want to prevent this navigation, we can just ignore it.
    */
  sealed trait RouterInitiated extends NavigationKind

  /** This navigation request was initiated from the browser
    * (e.g. suer clicking the browser "back" button).
    * The URL and browser history are already been updated by the time we receive this request.
    * If we want to "prevent" this navigation, we need to revert those changes.
    */
  sealed trait BrowserInitiated extends NavigationKind

  // --

  /** App-initiated navigation that will create a new history record ([[Router.pushState]]). */
  case object Push extends RouterInitiated

  /** App-initiated navigation that will replace the current history record ([[Router.replaceState]]). */
  case object Replace extends RouterInitiated

  /** Browser "back" navigation. */
  case object Back extends BrowserInitiated

  /** Browser "forward" navigation. */
  case object Forward extends BrowserInitiated

  /** Usually, navigation caused by a change to the URL's hash / fragment.
    *
    * More precisely, the browser moved to a history entry that has no Waypoint state. Usually
    * that's a new entry created by a `#fragment` change, but browsers don't tell us that for sure.
    * It can also be Back / Forward to an entry without our state, e.g. one that other code added
    * with `history.pushState`. Either way, Waypoint handles it as a new entry right after the
    * current one.
    */
  case object HashChange extends BrowserInitiated
}
