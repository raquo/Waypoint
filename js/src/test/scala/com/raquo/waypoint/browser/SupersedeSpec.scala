package com.raquo.waypoint.browser

import com.raquo.laminar.api.L._
import com.raquo.waypoint.NavigationEvent
import com.raquo.waypoint.fixtures.{AppPage, HistoryProbe, HistorySpy}
import com.raquo.waypoint.fixtures.AppPage._
import com.raquo.waypoint.navigation.NavigationKind
import org.scalajs.dom

/** A navigation that arrives while another one is still waiting for the guard, and replaces it.
  *
  * See [[BrowserNavigationSpec]] for how these tests work.
  */
class SupersedeSpec extends BrowserNavigationSpec {

  it("lets a browser Back supersede a pending router navigation, and decides it on its own merits") {

    val guardBus = new EventBus[Boolean]
    var defer = false
    var asked = List.empty[NavigationEvent[AppPage]]
    val router = makeRouter(preventNavigation = { ev =>
      asked = asked :+ ev
      if (defer) guardBus.events else EventStream.fromValue(false)
    })

    router.pushState(LoginPage) // index 1
    router.pushState(SignupPage) // index 2

    val entriesBefore = HistoryProbe.length

    defer = true
    router.pushState(TextPage("superseded")) // the guard for this one never answers

    expectCurrent(router, SignupPage, "/signup/test", navigationIndex = 2)

    HistorySpy.useAsync { spy =>
      // The user presses Back while the app is still deciding about the navigation above — the
      // "unsaved changes modal is on screen" case. The Back is what the user wants now, so it
      // takes over: the pending navigation is abandoned, and the Back put to the guard itself.
      HistoryProbe
        .afterPopStates(1) { spy.browserBack() }
        .map { _ =>
          asked shouldBe List(
            NavigationEvent[AppPage](LibraryPage(700), LoginPage, NavigationKind.Push, "/hello/login"),
            NavigationEvent[AppPage](LoginPage, SignupPage, NavigationKind.Push, "/signup/test"),
            NavigationEvent[AppPage](SignupPage, TextPage("superseded"), NavigationKind.Push, "/app/test/superseded"),
            // The app is still on SignupPage: the push above was never allowed.
            NavigationEvent[AppPage](SignupPage, LoginPage, NavigationKind.Back, "/hello/login")
          )
          withClue("superseding a navigation must not move the browser: ") {
            spy.moves shouldBe Nil
          }
          // The Back's own guard has not answered, so the browser has moved but the app has
          // not followed — as for any pending browser navigation.
          dom.window.location.href shouldBe (origin + "/hello/login")
          router.currentPageSignal.now() shouldBe SignupPage
        }
        .map { _ =>
          // Answering now answers the *Back*, not the navigation it replaced: the abandoned
          // `pushState` and its guard's subscription are gone.
          val askedBeforeAnswer = asked
          guardBus.emit(false)
          withClue("the answer must not make the router ask the guard again: ") {
            asked shouldBe askedBeforeAnswer
          }
          expectCurrent(router, LoginPage, "/hello/login", navigationIndex = 1)
          withClue("the superseded pushState must not have created an entry: ") {
            HistoryProbe.length shouldBe entriesBefore
          }
        }
        .map { _ =>
          // And the router carries on from where the Back left it, not from the index the
          // abandoned navigation was aiming at.
          defer = false
          val askedBeforePush = asked
          router.pushState(TextPage("after"))
          asked.drop(askedBeforePush.size) shouldBe List(
            NavigationEvent[AppPage](LoginPage, TextPage("after"), NavigationKind.Push, "/app/test/after")
          )
          expectCurrent(router, TextPage("after"), "/app/test/after", navigationIndex = 2)
        }
    }
  }

  it("lets a router navigation supersede a pending browser Back, building on where the browser is") {

    val guardBus = new EventBus[Boolean]
    var defer = false
    var asked = List.empty[NavigationEvent[AppPage]]
    val router = makeRouter(preventNavigation = { ev =>
      asked = asked :+ ev
      if (defer) guardBus.events else EventStream.fromValue(false)
    })

    router.pushState(LoginPage) // index 1
    router.pushState(SignupPage) // index 2

    val entriesBefore = HistoryProbe.length

    defer = true

    HistorySpy.useAsync { spy =>
      HistoryProbe
        .afterPopStates(1) { spy.browserBack() } // pending: neither undone nor committed
        .map { _ =>
          asked shouldBe List(
            NavigationEvent[AppPage](LibraryPage(700), LoginPage, NavigationKind.Push, "/hello/login"),
            NavigationEvent[AppPage](LoginPage, SignupPage, NavigationKind.Push, "/signup/test"),
            NavigationEvent[AppPage](SignupPage, LoginPage, NavigationKind.Back, "/hello/login")
          )

          // While a browser navigation is pending, router and browser disagree by design:
          // the browser has already moved, so the URL is the destination, but the router has
          // not rendered that page, and will not until the guard answers.
          dom.window.location.href shouldBe (origin + "/hello/login")
          router.currentPageSignal.now() shouldBe SignupPage

          // The app now navigates — a redirect, a click on a link still on screen. It supersedes
          // the Back, and is allowed.
          defer = false
          router.pushState(LibraryPage(100))

          // The app is still on SignupPage: the Back was never allowed.
          asked.drop(3) shouldBe List(
            NavigationEvent[AppPage](SignupPage, LibraryPage(100), NavigationKind.Push, "/app/library/100")
          )
          withClue("superseding must not move the browser back first: ") {
            spy.moves shouldBe Nil
          }

          // `pushState` appends after the entry the *browser* stands on — the one the superseded
          // Back moved it to — so that is what the new entry follows, and its index must follow
          // too, or a later Back to it would read as a Forward. It also means the entry the
          // browser moved away from is overwritten rather than added to.
          expectCurrent(router, LibraryPage(100), "/app/library/100", navigationIndex = 2)
          HistoryProbe.length shouldBe entriesBefore
        }
        .flatMap { _ =>
          // The stack this leaves is coherent: Back from here lands on the entry the superseded
          // Back had moved to, and is recognized as a Back.
          HistoryProbe.afterPopStates(1) { spy.browserBack() }.map { _ =>
            asked.drop(4) shouldBe List(
              NavigationEvent[AppPage](LibraryPage(100), LoginPage, NavigationKind.Back, "/hello/login")
            )
            expectCurrent(router, LoginPage, "/hello/login", navigationIndex = 1)
            spy.moves shouldBe Nil
          }
        }
    }
  }

  it("brings the browser home when a navigation that superseded a pending Back is itself prevented") {

    // The case that makes superseding more than bookkeeping. The `pushState` below writes
    // nothing to history, so there seems nothing to undo when it is refused — but the browser is
    // one entry from the app, because the Back this navigation superseded moved it there and was
    // never undone. Undoing a refused navigation can not mean inverting that navigation; it means
    // putting the browser back where the app is.
    val guardBus = new EventBus[Boolean]
    var defer = false
    var prevent = false
    val router = makeRouter(preventNavigation = { _ =>
      if (defer) guardBus.events else EventStream.fromValue(prevent)
    })

    router.pushState(LoginPage) // index 1
    router.pushState(SignupPage) // index 2

    defer = true

    HistorySpy.useAsync { spy =>
      HistoryProbe
        .afterPopStates(1) { spy.browserBack() } // pending
        .flatMap { _ =>
          dom.window.location.href shouldBe (origin + "/hello/login")

          defer = false
          prevent = true
          // Refusing this one must move the browser forward again, even though the refused
          // navigation never touched history itself. Hence a popstate to wait for.
          HistoryProbe.afterPopStates(1) { router.pushState(LibraryPage(100)) }.map { _ =>
            withClue("the browser must be returned to the committed entry: ") {
              spy.moves shouldBe List(1)
            }
            expectCurrent(router, SignupPage, "/signup/test", navigationIndex = 2)
          }
        }
        .flatMap { _ =>
          // Nothing is wedged: a Back now behaves completely normally again.
          prevent = false
          spy.reset()
          HistoryProbe.afterPopStates(1) { spy.browserBack() }.map { _ =>
            expectCurrent(router, LoginPage, "/hello/login", navigationIndex = 1)
            spy.moves shouldBe Nil
          }
        }
    }
  }

  it("lets a second Back supersede the first while the first one's guard is still pending") {

    // Two Backs far enough apart that each gets its own popstate, with a guard slow enough that
    // the first is still unanswered when the second arrives. The second must supersede the first
    // rather than be rejected outright: rejecting it would undo it on the spot, moving the
    // browser back to where it started, so answering the first would render an entry the browser
    // is no longer on — desynchronizing page, URL and index.
    val guardBus = new EventBus[Boolean]
    var asked = List.empty[NavigationEvent[AppPage]]
    val router = makeRouter(preventNavigation = { ev =>
      asked = asked :+ ev
      if (ev.kind == NavigationKind.Back) guardBus.events else EventStream.fromValue(false)
    })

    router.pushState(LoginPage) // index 1
    router.pushState(SignupPage) // index 2
    router.pushState(TextPage("c")) // index 3

    HistorySpy.useAsync { spy =>
      HistoryProbe
        .afterPopStates(1) { spy.browserBack() } // to index 2, pending
        .flatMap { _ =>
          HistoryProbe.afterPopStates(1) { spy.browserBack() } // to index 1, supersedes it
        }
        .map { _ =>
          withClue("neither Back was refused, so neither may have been undone: ") {
            spy.moves shouldBe Nil
          }
          asked shouldBe List(
            NavigationEvent[AppPage](LibraryPage(700), LoginPage, NavigationKind.Push, "/hello/login"),
            NavigationEvent[AppPage](LoginPage, SignupPage, NavigationKind.Push, "/signup/test"),
            NavigationEvent[AppPage](SignupPage, TextPage("c"), NavigationKind.Push, "/app/test/c"),
            NavigationEvent[AppPage](TextPage("c"), SignupPage, NavigationKind.Back, "/signup/test"),
            // The app is still on TextPage("c"), so the second Back is a move from there too,
            // two entries back, not a move from SignupPage that the app never showed.
            NavigationEvent[AppPage](TextPage("c"), LoginPage, NavigationKind.Back, "/hello/login")
          )
          dom.window.location.href shouldBe (origin + "/hello/login")
          router.currentPageSignal.now() shouldBe TextPage("c")

          // One answer resolves the navigation actually outstanding — the second Back — and the
          // app lands where the browser really is, not one entry behind it.
          val askedBeforeAnswer = asked
          guardBus.emit(false)

          expectCurrent(router, LoginPage, "/hello/login", navigationIndex = 1)
          withClue("the answer must not make the router ask the guard again: ") {
            asked shouldBe askedBeforeAnswer
          }
        }
    }
  }

  it("places an entry it never stamped relative to the browser, not relative to the app") {

    // A hash change appends an entry with no state, so there is no index to place it by and the
    // router assumes the browser appended it right where it stood. "Where it stood" is the
    // browser's entry, not the app's: the same entry until a browser navigation is waiting on the
    // guard, and this one is. Measuring the undo from the app's entry would make the router go one
    // entry short, land somewhere it does not recognize, and re-ask the guard about an entry it is
    // only passing through.
    val guardBus = new EventBus[Boolean]
    var defer = false
    var prevent = false
    val router = makeRouter(preventNavigation = { _ =>
      if (defer) guardBus.events else EventStream.fromValue(prevent)
    })

    router.pushState(LoginPage) // index 1
    router.pushState(SignupPage) // index 2

    HistorySpy.useAsync { spy =>
      HistoryProbe
        .afterPopStates(1) { spy.browserBack() } // allowed, so there is something to go forward to
        .map { _ =>
          expectCurrent(router, LoginPage, "/hello/login", navigationIndex = 1)
        }
        .flatMap { _ =>
          defer = true
          // The Forward moves the browser to index 2 and stops there, unanswered.
          HistoryProbe.afterPopStates(1) { spy.browserForward() }.map { _ =>
            dom.window.location.href shouldBe (origin + "/signup/test")
            router.currentPageSignal.now() shouldBe LoginPage
          }
        }
        .flatMap { _ =>
          defer = false
          prevent = true
          spy.reset()
          // Now the hash changes — an in-page anchor, a manual edit of the URL. It supersedes the
          // Forward, and is refused. Getting home is two entries back: the hash entry the browser
          // just created, and the one the superseded Forward had taken it to.
          HistoryProbe.afterPopStates(2) { dom.window.location.hash = "#section" }.map { _ =>
            withClue("the undo must span the hash entry and the superseded Forward: ") {
              spy.moves shouldBe List(-2)
            }
            expectCurrent(router, LoginPage, "/hello/login", navigationIndex = 1)
          }
        }
    }
  }
}
