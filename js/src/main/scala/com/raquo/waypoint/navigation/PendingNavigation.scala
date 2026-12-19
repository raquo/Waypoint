package com.raquo.waypoint.navigation

import com.raquo.airstream.ownership.Subscription

/** A navigation that waits for `preventNavigation` to answer, or, if allowed, for the router's
  * undo of an earlier navigation to land.
  *
  * The router keeps the one pending navigation in `pendingNavigationOpt`. When it takes it out
  * (the guard answered, or a newer navigation superseded it), it calls [[killGuard]], so that
  * anything the guard's stream started (a confirmation dialog, a server request) is stopped.
  */
final private[waypoint] class PendingNavigation[Page](
  val request: NavigationRequest[Page]
) {

  private var guardSubscriptionOpt: Option[Subscription] = None

  private var isGuardKilled: Boolean = false

  private var _isAllowed: Boolean = false

  /** True if the guard allowed this navigation, and the router waits for its undo to land before
    * it commits it (see `Router.resolveNavigation`).
    */
  def isAllowed: Boolean = _isAllowed

  def allow(): Unit = {
    _isAllowed = true
  }

  /** Remembers the guard's subscription, so that [[killGuard]] can kill it. If [[killGuard]] was
    * already called (e.g. a sync guard answered before we got its subscription), kills it now.
    */
  def holdGuard(subscription: Subscription): Unit = {
    if (isGuardKilled) {
      subscription.kill()
    } else {
      guardSubscriptionOpt = Some(subscription)
    }
  }

  def killGuard(): Unit = {
    isGuardKilled = true
    guardSubscriptionOpt.foreach(_.kill())
    guardSubscriptionOpt = None
  }
}
