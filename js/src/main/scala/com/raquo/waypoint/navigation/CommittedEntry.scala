package com.raquo.waypoint.navigation

/** The history entry the app is on: what Waypoint saved in it when the app's navigation to it
  * committed.
  *
  * The router keeps it so that, if the browser deletes this entry (see `Router.appEntryIsGone`),
  * it can write the same page, URL and title into the entry the browser is on.
  *
  * @param indexOpt     `None` if the entry has no index of ours, e.g. a page saved by Waypoint
  *                     v10.0.0-M7 or older.
  * @param pageOpt      `None` if the app has no page, because the initial load failed (e.g.
  *                     `routeFallback` threw).
  * @param relativeUrl  The entry's URL, which can differ from the page's URL, e.g. on initial
  *                     load, or when `routeFallback` gave the page.
  * @param pageTitleOpt `None` if we kept the document title, e.g. `getPageTitle` threw.
  */
private[waypoint] final class CommittedEntry[Page](
  val indexOpt: Option[Int],
  val pageOpt: Option[Page],
  val relativeUrl: String,
  val pageTitleOpt: Option[String]
)
