package com.raquo.waypoint.navigation

/** Where a navigation wants to go. */
private[waypoint] class NavigationRequest[Page](
  val page: Page,
  val kind: NavigationKind,
  val relativeUrl: String
)
