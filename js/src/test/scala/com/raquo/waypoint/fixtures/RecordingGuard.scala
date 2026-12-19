package com.raquo.waypoint.fixtures

import com.raquo.laminar.api.L._
import com.raquo.waypoint.NavigationEvent
import com.raquo.waypoint.fixtures.RecordingGuard.Answer
import com.raquo.waypoint.fixtures.RecordingGuard.Answer.{Allow, Defer, Prevent}
import com.raquo.waypoint.navigation.NavigationKind

/** A `preventNavigation` guard for tests. Records every event it's asked about, and answers each
  * by its kind, with [[answer]]. Pass it as is: `makeRouter(preventNavigation = guard)`.
  *
  * Tests change [[answer]] as they go, e.g. `guard.answer = _ => Prevent`. For [[Defer]], the
  * test answers later with `guard.bus.emit(...)`.
  */
final class RecordingGuard(
  var answer: NavigationKind => Answer
) extends (NavigationEvent[AppPage] => EventStream[Boolean]) {

  /** Every event the guard was asked about, in order. Tests may reset it, e.g. after setup. */
  var asked: List[NavigationEvent[AppPage]] = Nil

  /** Deferred answers: true prevents the navigation. */
  val bus: EventBus[Boolean] = new EventBus[Boolean]

  override def apply(ev: NavigationEvent[AppPage]): EventStream[Boolean] = {
    asked = asked :+ ev
    answer(ev.kind) match {
      case Allow => EventStream.fromValue(false)
      case Prevent => EventStream.fromValue(true)
      case Defer => bus.events
    }
  }
}

object RecordingGuard {

  /** How a [[RecordingGuard]] answers a navigation. */
  sealed trait Answer

  object Answer {

    /** Allows the navigation at once. */
    case object Allow extends Answer

    /** Prevents the navigation at once. */
    case object Prevent extends Answer

    /** Answers later, with whatever the test emits into [[RecordingGuard.bus]]. */
    case object Defer extends Answer
  }
}
