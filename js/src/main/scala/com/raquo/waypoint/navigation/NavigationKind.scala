package com.raquo.waypoint.navigation

sealed trait NavigationKind

object NavigationKind {

  /** This navigation request was initiated by your app, via the router.
    * Waypoint does not update the URL or the browser history until the navigation is allowed.
    * So to prevent it, Waypoint just drops it. (If it replaced a pending browser navigation,
    * the browser may not be on the app's history entry, so Waypoint also sends it back there.)
    */
  sealed trait RouterInitiated extends NavigationKind

  /** This navigation request was initiated from the browser
    * (e.g. user clicking the browser "back" button).
    * The URL and browser history have already been updated by the time Waypoint receives this request.
    * So to "prevent" this navigation, Waypoint sends the browser back to the entry it came from.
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

  /** Navigation caused by a change to the URL's `#fragment`.
    *
    * More precisely, the browser moved to a history entry with `null` state. That's a new entry
    * created by a `#fragment` change, right after the current one. (Waypoint saves its state in
    * every other entry, and other code must not add entries, see the README.)
    *
    * Waypoint saves its index in the new entry right away, even if the navigation is then
    * prevented or superseded. So if the user comes back to that entry later, that's a
    * [[Back]] / [[Forward]] navigation, like for any other entry.
    */
  case object HashChange extends BrowserInitiated
}
