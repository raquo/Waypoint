package com.raquo.waypoint.navigation

private[waypoint] class NavigationRequest[Page](
  val page: Page,
  val kind: NavigationKind,
  val relativeUrl: String,
  val pageTitleOpt: Option[String], // None if `getPageTitle` threw
  val destinationIndex: Int
)
