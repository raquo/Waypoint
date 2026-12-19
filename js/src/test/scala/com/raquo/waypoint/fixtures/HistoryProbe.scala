package com.raquo.waypoint.fixtures

import org.scalajs.dom

import scala.concurrent.{ExecutionContext, Future, Promise}
import scala.scalajs.js
import scala.scalajs.js.timers

// #Note[AI-impl]
/** Read-only view of the browser state that the router maintains, plus a way to wait for the
  * browser to finish processing a real history navigation.
  */
object HistoryProbe {

  /** Default time budget for a real history navigation to produce its `popstate` event(s). */
  val defaultTimeoutMs: Double = 2000

  /** Default quiet period observed after the expected `popstate` events, to catch unexpected
    * extra ones. Costs this much per [[afterPopStates]] call, worth it: the events it catches
    * are ones the end-state assertions can not see.
    */
  val defaultSettleMs: Double = 50

  /** Default quiet period for [[afterPopStatesSettle]]: it must outlast the gap between a burst's
    * events and the `popstate` of the router's undo that follows them.
    *
    * Measured in headless Chrome, 20 runs each, with the router preventing every move: after 2
    * or 3 quick Backs, the undo's `popstate` came at most 9 ms after the previous event. The
    * browser also drops undos: for 2 Backs the router asked for 2 undos and got 1 `popstate`
    * (see `RapidPressesSpec` and `HistoryEventsSpec`). An earlier router measured 11-21 ms here, and a 20 ms window
    * flaked, so this leaves a wide margin.
    */
  val defaultBurstQuietMs: Double = 100

  /** Absolute URL of the current history entry, e.g. "http://localhost:52341/signup/test". */
  def url: String = dom.window.location.href

  /** Number of entries in the session history. Shared by the whole suite (one browser page),
    * so only ever assert on the *difference* across a navigation, never on the value itself.
    */
  def length: Int = dom.window.history.length

  /** Raw History API state of the current entry. The router writes `{waypoint: {index, page}}`. */
  def state: js.Any = dom.window.history.state

  /** JSON of the current entry's state, to compare states by their contents. */
  def stateJson: String = js.JSON.stringify(state)

  /** The navigation index that the router saved in the current history entry.
    *
    * It is what lets the router tell a Back from a Forward, including between two entries with
    * identical URLs, which nothing else can distinguish.
    */
  def navigationIndex: Option[Int] = {
    waypointData.flatMap { data =>
      (data.index: Any) match {
        case index: Int => Some(index)
        case _ => None
      }
    }
  }

  /** The serialized page that the router saved in the current history entry.
    * `None` if it saved only the index.
    */
  def serializedPage: Option[String] = {
    waypointData.flatMap { data =>
      (data.page: Any) match {
        case pageStr: String => Some(pageStr)
        case _ => None
      }
    }
  }

  /** Our `waypoint` field of the current entry's state, if it has one, and it's an object.
    *
    * We read it here by hand, not with `HistoryCodec`, so that the tests check the format.
    */
  private def waypointData: Option[js.Dynamic] = {
    asObject(state).map(_.waypoint).flatMap(asObject)
  }

  private def asObject(value: js.Any): Option[js.Dynamic] = {
    if (value != null && js.typeOf(value) == "object") {
      Some(value.asInstanceOf[js.Dynamic]) // Safe: casts to JS types are not checked in Scala.js
    } else {
      None
    }
  }

  /** Runs `action`, then resolves once the window has fired exactly `count` `popstate` events.
    *
    * The count is the point of the helper: an allowed browser navigation produces exactly one
    * popstate, whereas a *prevented* one produces two — the navigation itself, and the
    * `history.go(delta)` the router makes to undo it (which the router then ignores).
    *
    * "Exactly" is enforced in both directions. Too few events, and the call times out. Too many,
    * and it fails as soon as the extra one arrives — which is why it keeps listening for
    * `settleMs` after the expected events instead of resolving immediately. An unexpected extra
    * navigation is easy for the final-state assertions to miss: an extra Back followed by an extra
    * Forward leaves the page, the URL and the index exactly where the test expects them.
    *
    * The listener is registered here, i.e. after the router registered its own in its constructor,
    * so it runs after the router has already handled the event and the router's observable state
    * is settled by the time the Future resolves.
    */
  def afterPopStates(
    count: Int,
    timeoutMs: Double = defaultTimeoutMs,
    settleMs: Double = defaultSettleMs
  )(
    action: => Unit
  ): Future[Unit] = {
    require(count > 0, s"afterPopStates needs a positive count, got $count")

    val promise = Promise[Unit]()
    var seen = 0
    var timeoutHandle: Option[timers.SetTimeoutHandle] = None
    var settleHandle: Option[timers.SetTimeoutHandle] = None

    def stopListening(handler: js.Function1[dom.PopStateEvent, Unit]): Unit = {
      dom.window.removeEventListener("popstate", handler)
      timeoutHandle.foreach(timers.clearTimeout)
      settleHandle.foreach(timers.clearTimeout)
    }

    lazy val handler: js.Function1[dom.PopStateEvent, Unit] = { _ =>
      seen += 1
      if (seen == count) {
        settleHandle = Some(
          timers.setTimeout(settleMs) {
            stopListening(handler)
            promise.trySuccess(())
            ()
          }
        )
      } else if (seen > count) {
        stopListening(handler)
        promise.tryFailure(
          new AssertionError(
            s"Expected exactly $count popstate event(s), but a further one arrived (seen: $seen). Current URL: $url"
          )
        )
        ()
      }
    }

    dom.window.addEventListener("popstate", handler)

    timeoutHandle = Some(
      timers.setTimeout(timeoutMs) {
        stopListening(handler)
        promise.tryFailure(
          new AssertionError(
            s"Timed out after ${timeoutMs.toInt}ms waiting for $count popstate event(s), saw $seen. Current URL: $url"
          )
        )
        ()
      }
    )

    action

    promise.future
  }

  /** Runs `action` and resolves, with the number of `popstate` events seen, once none has
    * arrived for `quietMs`.
    *
    * For bursts, where the exact count is not predictable: the browser can merge traversals
    * queued in the same tick, and send no event at all for one it merged away (see
    * `HistoryEventsSpec`).
    *
    * Never settling is itself the failure to catch — an undo the router does not recognize as
    * its own becomes an endless bounce — so the overall timeout is what reports it.
    */
  def afterPopStatesSettle(
    quietMs: Double = defaultBurstQuietMs,
    timeoutMs: Double = defaultTimeoutMs
  )(
    action: => Unit
  ): Future[Int] = {
    val promise = Promise[Int]()
    var seen = 0
    var quietHandle: Option[timers.SetTimeoutHandle] = None
    var timeoutHandle: Option[timers.SetTimeoutHandle] = None

    def stopListening(handler: js.Function1[dom.PopStateEvent, Unit]): Unit = {
      dom.window.removeEventListener("popstate", handler)
      quietHandle.foreach(timers.clearTimeout)
      timeoutHandle.foreach(timers.clearTimeout)
    }

    lazy val handler: js.Function1[dom.PopStateEvent, Unit] = { _ =>
      seen += 1
      quietHandle.foreach(timers.clearTimeout)
      quietHandle = Some(
        timers.setTimeout(quietMs) {
          stopListening(handler)
          promise.trySuccess(seen)
          ()
        }
      )
    }

    dom.window.addEventListener("popstate", handler)

    timeoutHandle = Some(
      timers.setTimeout(timeoutMs) {
        stopListening(handler)
        promise.tryFailure(
          new AssertionError(
            s"popstate events never stopped arriving within ${timeoutMs.toInt}ms (seen: $seen) — " +
              s"the router is most likely bouncing between history entries. Current URL: $url"
          )
        )
        ()
      }
    )

    action

    promise.future
  }

  /** Like [[afterPopStatesSettle]], and also records `record(ev)` for every `popstate`, in order.
    *
    * `record` runs after the router handled the event, if the router was created before this
    * call (its listener is registered first).
    */
  def recordPopStatesSettle[A](
    record: dom.PopStateEvent => A
  )(
    action: => Unit
  )(implicit
    ec: ExecutionContext
  ): Future[List[A]] = {
    var seen = List.empty[A]
    val handler: js.Function1[dom.PopStateEvent, Unit] = { ev =>
      seen = seen :+ record(ev)
    }
    dom.window.addEventListener("popstate", handler)
    afterPopStatesSettle()(action)
      .map { count =>
        dom.window.removeEventListener("popstate", handler)
        assert(seen.length == count, s"Recorded ${seen.length} popstate event(s), but saw $count")
        seen
      }
      .recover { case err =>
        dom.window.removeEventListener("popstate", handler)
        throw err
      }
  }
}
