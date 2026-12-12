package com.raquo.waypoint.navigation

/** Where an undo of a prevented browser navigation is meant to land.
  *
  * @see [[Router.pendingUndoOpt]]
  */
final class UndoExpectation(
  val index: Int,
  val relativeUrl: String
) {

  /** @param entryIndexOpt index on the entry the browser just moved to, if it has one */
  def matches(entryIndexOpt: Option[Int], entryRelativeUrl: String): Boolean = {
    entryIndexOpt match {
      case Some(entryIndex) =>
        entryIndex == index
      case None =>
        // An entry with no state of ours has no index, so its URL is all we can match on.
        // The router saves its index into every entry it shows a page for, so this only
        // happens if other code replaced that entry's state, or if the initial URL matched
        // no route and `routeFallback` threw.
        entryRelativeUrl == relativeUrl
    }
  }
}
