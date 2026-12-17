package com.raquo.waypoint.fixtures

import org.scalajs.dom

import scala.concurrent.{ExecutionContext, Future}
import scala.scalajs.js
import scala.scalajs.js.annotation.JSGlobal
import scala.util.{Failure, Success, Try}

/** Puts the session history into the same state before every test. Used by [[FreshHistorySpec]].
  *
  * All specs run in one browser page, so they share its session history. Without a reset,
  * `history.length` depends on which specs ran before. Also, Chrome keeps at most 50 entries: past
  * that, a push drops the oldest entry, and `history.length` stays at 50.
  *
  * The test page's history entries, after a [[rewind]]:
  *  - Index 0, the spare: usually the entry the test page was loaded on. Nothing should go here.
  *  - Index 1, the anchor: every test starts here. Its URL and state are always the same.
  *  - After that: entries left over from earlier tests. The test's first push drops them.
  *
  * Before index 0, there is the blank page the browser started on. Going back to it would unload
  * the test page, and the test runner with it, and the run would crash with an unclear error. The
  * spare entry prevents that. E.g. if a router that should be dead is still alive, and steps back
  * from the anchor, it lands on the spare entry instead, and the rewind fails with a clear message.
  */
object HistoryReset {

  /** The `history.state` of the anchor entry. A plain string, not in Waypoint's format. */
  val anchorState: String = "waypoint-test-anchor"

  /** The anchor entry's index among the test page's entries (see `currentIndex`). */
  val anchorIndex: Int = 1

  /** The URL that the browser loaded the test page from, before any test changed it. */
  lazy val originalUrl: String = {
    dom.window.performance.getEntriesByType("navigation").headOption match {
      case Some(entry) =>
        entry.name
      case None =>
        throw new HistoryResetException("HistoryReset: the browser has no navigation timing entry for the test page")
    }
  }

  /** Goes back to the anchor entry, and resets its URL and state. On the first call, creates it.
    *
    * Kill all routers before calling this. If a router handles the rewind's popstate and moves the
    * browser, the rewind fails.
    */
  def rewind()(implicit ec: ExecutionContext): Future[Unit] = {
    Future.fromTry(Try(currentIndex())).flatMap { index =>
      val stepsBack = index - anchorIndex
      val arrived =
        if (index == 0) {
          // We're on the entry the test page was loaded on, so nothing was pushed yet. This entry
          // becomes the spare, and we push the anchor entry after it.
          dom.window.history.pushState(null, "", originalUrl)
          Future.successful(())
        } else if (stepsBack == 0) {
          Future.successful(())
        } else {
          // After the popstate, this waits a short quiet period (50 ms by default), and fails if
          // another popstate arrives, e.g. because a router that should be dead is still alive,
          // and moved the browser again.
          HistoryProbe.afterPopStates(count = 1) {
            dom.window.history.go(-stepsBack)
          }
        }
      arrived.transform {
        case Success(_) =>
          dom.window.history.replaceState(anchorState, "", originalUrl)
          val newIndex = currentIndex()
          if ((HistoryProbe.state: Any) == anchorState && newIndex == anchorIndex) {
            Success(())
          } else {
            Failure(new HistoryResetException(
              s"HistoryReset: expected to be on the anchor entry, but history.state is " +
                s"${HistoryProbe.stateJson}, navigation index is $newIndex, URL is ${HistoryProbe.url}"
            ))
          }
        case Failure(err) =>
          // Scala's Futures wrap a failure that is an `Error` (e.g. `AssertionError` from
          // `HistoryProbe`) in an `ExecutionException`. Unwrap it to show the real message.
          val cause = err match {
            case boxed: java.util.concurrent.ExecutionException if boxed.getCause != null =>
              boxed.getCause
            case _ =>
              err
          }
          Failure(new HistoryResetException(
            s"HistoryReset: failed to go back $stepsBack entries: ${cause.getMessage}",
            cause
          ))
      }
    }
  }

  /** Index of the current entry among the test page's history entries, starting from 0.
    *
    * The History API can't tell us this. The Navigation API can: it only sees the entries of our
    * own origin, so the browser's blank start page is not counted.
    */
  private def currentIndex(): Int = {
    if (js.typeOf(js.Dynamic.global.navigation) == "undefined") {
      throw new HistoryResetException(
        "HistoryReset: this browser has no Navigation API (`window.navigation`), which the test setup needs"
      )
    } else {
      NavigationApi.currentEntry.index
    }
  }

  /** The parts of the browser's Navigation API that we need. scalajs-dom has no facade for it. */
  @js.native
  @JSGlobal("navigation")
  private object NavigationApi extends js.Object {

    def currentEntry: NavigationHistoryEntry = js.native
  }

  @js.native
  private trait NavigationHistoryEntry extends js.Object {

    /** Position of this entry among the history entries of our own origin, starting from 0. */
    def index: Int = js.native
  }
}

/** A failure of the test setup, not of the test itself. Not an `AssertionError`, because Scala's
  * Futures wrap `Error`s in an `ExecutionException` with the unhelpful message "Boxed Exception".
  */
class HistoryResetException(message: String, cause: Throwable = null) extends Exception(message, cause)
