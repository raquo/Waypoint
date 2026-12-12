package com.raquo.waypoint

class WaypointException(
  message: String,
  cause: Throwable = null
) extends Exception(
  s"[Waypoint] $message",
  cause
)
