package com.raquo.waypoint.browser

import com.raquo.laminar.api.L._
import com.raquo.waypoint.fixtures.{HistoryProbe, HistorySpy}
import com.raquo.waypoint.fixtures.AppPage._

/** Several Back / Forward presses in quick succession, before the router has dealt with the first.
  *
  * See [[BrowserNavigationSpec]] for how these tests work.
  */
class RapidPressesSpec extends BrowserNavigationSpec {

  it("recovers from a burst of rapid Back presses that are all prevented") {

    // Rapid prevented Backs stress the undo: a later Back's popstate can arrive before an
    // earlier undo's, so recognizing an undo must not rely on ordering. Every correction aims at
    // the committed entry, however far the browser wandered, keeping page, URL and index in sync.
    var prevent = false
    val router = makeRouter(preventNavigation = _ => EventStream.fromValue(prevent))

    router.pushState(LoginPage) // index 1
    router.pushState(SignupPage) // index 2
    router.pushState(TextPage("c")) // index 3

    expectCurrent(router, TextPage("c"), "/app/test/c", navigationIndex = 3)

    HistorySpy.useAsync { spy =>
      prevent = true
      HistoryProbe
        .afterPopStatesSettle() { spy.browserBack(); spy.browserBack() }
        .map { _ =>
          // Whatever the browser did with two queued traversals, every correction the router
          // made went forward, toward the entry it is committed to.
          spy.moves should not be empty
          all(spy.moves) should be > 0
          // And all three answers agree again: rendered page, URL, and stamped index.
          expectCurrent(router, TextPage("c"), "/app/test/c", navigationIndex = 3)
        }
        .flatMap { _ =>
          // The router is not wedged afterwards: a single Back now behaves completely normally.
          prevent = false
          spy.reset()
          HistoryProbe.afterPopStates(1) { spy.browserBack() }.map { _ =>
            expectCurrent(router, SignupPage, "/signup/test", navigationIndex = 2)
            spy.moves shouldBe Nil
          }
        }
        .map { _ =>
          // And the committed index survived the burst: a fresh push continues from 2, not from
          // whichever entry the browser happened to touch along the way.
          router.pushState(LoginPage)
          expectCurrent(router, LoginPage, "/hello/login", navigationIndex = 3)
        }
    }
  }

  it("recovers from a burst of three rapid Back presses that are all prevented") {

    var prevent = false
    val router = makeRouter(preventNavigation = _ => EventStream.fromValue(prevent))

    router.pushState(LoginPage) // index 1
    router.pushState(SignupPage) // index 2
    router.pushState(TextPage("c")) // index 3

    HistorySpy.useAsync { spy =>
      prevent = true
      HistoryProbe
        .afterPopStatesSettle() { spy.browserBack(); spy.browserBack(); spy.browserBack() }
        .map { _ =>
          spy.moves should not be empty
          all(spy.moves) should be > 0
          expectCurrent(router, TextPage("c"), "/app/test/c", navigationIndex = 3)
        }
    }
  }

  it("recovers from a burst of rapid Forward presses that are all prevented") {

    // Mirror image of the Back burst: the undo moves by a negative delta greater than one.
    var prevent = false
    val router = makeRouter(preventNavigation = _ => EventStream.fromValue(prevent))

    router.pushState(LoginPage) // index 1
    router.pushState(SignupPage) // index 2
    router.pushState(TextPage("c")) // index 3

    HistorySpy.useAsync { spy =>
      // Walk back two entries with the guard allowing, so there is somewhere to go forward to.
      HistoryProbe
        .afterPopStatesSettle() { spy.browserBack(); spy.browserBack() }
        .map { _ =>
          expectCurrent(router, LoginPage, "/hello/login", navigationIndex = 1)
        }
        .flatMap { _ =>
          prevent = true
          spy.reset()
          HistoryProbe
            .afterPopStatesSettle() { spy.browserForward(); spy.browserForward() }
            .map { _ =>
              spy.moves should not be empty
              all(spy.moves) should be < 0
              expectCurrent(router, LoginPage, "/hello/login", navigationIndex = 1)
            }
        }
    }
  }

  it("commits every navigation in a burst of rapid Back presses when they are allowed") {

    val router = makeRouter() // allows everything

    router.pushState(LoginPage) // index 1
    router.pushState(SignupPage) // index 2
    router.pushState(TextPage("c")) // index 3

    HistorySpy.useAsync { spy =>
      HistoryProbe
        .afterPopStatesSettle() { spy.browserBack(); spy.browserBack() }
        .map { _ =>
          withClue("an allowed navigation must not be undone: ") {
            spy.moves shouldBe Nil
          }
          expectCurrent(router, LoginPage, "/hello/login", navigationIndex = 1)
        }
    }
  }
}
