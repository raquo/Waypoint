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

  it("if pushState throws after the push superseded a pending Back, reports the error, and brings the browser back to the app's entry") {

    // As if the guard prevented the push: the browser is on the Back's entry, so we undo that.
    val guardBus = new EventBus[Boolean]
    var defer = false
    var asked = List.empty[NavigationEvent[AppPage]]
    val router = makeRouter(preventNavigation = { ev =>
      asked = asked :+ ev
      if (defer && ev.kind == NavigationKind.Back) guardBus.events else EventStream.fromValue(false)
    })

    router.pushState(LoginPage) // index 1
    router.pushState(SignupPage) // index 2
    val entriesBefore = HistoryProbe.length
    defer = true

    HistorySpy.useAsync { spy =>
      HistoryProbe
        .afterPopStates(1) { spy.browserBack() } // pending
        .flatMap { _ =>
          asked = Nil
          HistoryProbe.afterPopStates(1) {
            withThrowingHistoryMethod("pushState") {
              router.pushState(LibraryPage(100))
            }
          }
        }
        .map { _ =>
          asked shouldBe List(
            NavigationEvent[AppPage](SignupPage, LibraryPage(100), NavigationKind.Push, "/app/library/100")
          )
          takeUnhandledErrors().map(_.getMessage) shouldBe List("Test pushState failed")
          spy.moves shouldBe List(1)
          expectCurrent(router, SignupPage, "/signup/test", navigationIndex = 2)
          dom.document.title shouldBe "SignupPage"
          HistoryProbe.length shouldBe entriesBefore

          withClue("the superseded Back's late answer is ignored: ") {
            guardBus.emit(false)
            expectCurrent(router, SignupPage, "/signup/test", navigationIndex = 2)
          }
        }
        .flatMap { _ =>
          defer = false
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

  it("when a hash change deletes the app's entry and the guard prevents it, writes the app's entry where the browser is") {

    // The app is on index 3. The user jumps back 2, and while the guard decides, clicks an
    // `#anchor` (here: sets `location.hash`). The browser adds the hash entry at index 2, and
    // deletes the entries after index 1, including the app's entry. There's no entry to undo
    // to, so the router writes the app's entry into the hash entry.
    val guardBus = new EventBus[Boolean]
    var defer = false
    var prevent = false
    var asked = List.empty[NavigationEvent[AppPage]]
    val router = makeRouter(preventNavigation = { ev =>
      asked = asked :+ ev
      if (defer) guardBus.events else EventStream.fromValue(prevent)
    })

    router.pushState(LoginPage) // index 1
    router.pushState(SignupPage) // index 2
    router.pushState(TextPage("three")) // index 3
    val entriesBefore = HistoryProbe.length
    defer = true

    HistorySpy.useAsync { spy =>
      HistoryProbe
        .afterPopStates(1) { spy.browserGo(-2) } // pending
        .flatMap { _ =>
          defer = false
          prevent = true
          HistoryProbe.afterPopStates(1) { dom.window.location.hash = "#section" }.map { _ =>
            asked shouldBe List(
              NavigationEvent[AppPage](LibraryPage(700), LoginPage, NavigationKind.Push, "/hello/login"),
              NavigationEvent[AppPage](LoginPage, SignupPage, NavigationKind.Push, "/signup/test"),
              NavigationEvent[AppPage](SignupPage, TextPage("three"), NavigationKind.Push, "/app/test/three"),
              NavigationEvent[AppPage](TextPage("three"), LoginPage, NavigationKind.Back, "/hello/login"),
              NavigationEvent[AppPage](TextPage("three"), LoginPage, NavigationKind.HashChange, "/hello/login#section")
            )
            withClue("no `history.go`, since the app's entry is gone: ") {
              spy.moves shouldBe Nil
            }
            expectCurrent(router, TextPage("three"), "/app/test/three", navigationIndex = 2)
            withClue("the browser deleted entries 2 and 3, and added one: ") {
              HistoryProbe.length shouldBe (entriesBefore - 1)
            }

            // Not stuck waiting for an undo that would never land.
            prevent = false
            router.pushState(SignupPage)
            expectCurrent(router, SignupPage, "/signup/test", navigationIndex = 3)
          }
        }
        .flatMap { _ =>
          HistoryProbe.afterPopStates(1) { spy.browserBack() }.map { _ =>
            asked.drop(6) shouldBe List(
              NavigationEvent[AppPage](SignupPage, TextPage("three"), NavigationKind.Back, "/app/test/three")
            )
            expectCurrent(router, TextPage("three"), "/app/test/three", navigationIndex = 2)
            spy.moves shouldBe Nil
          }
        }
    }
  }

  it("when a hash change deletes the app's entry, the guard prevents it, and replaceState throws, reports the error, and makes the browser's entry the app's entry") {

    // Like the test above, but the browser can't write the app's page and URL into the hash
    // entry. The app stays on its page, and later navigations count from the hash entry.
    val guardBus = new EventBus[Boolean]
    var defer = false
    var prevent = false
    var asked = List.empty[NavigationEvent[AppPage]]
    val router = makeRouter(preventNavigation = { ev =>
      asked = asked :+ ev
      if (defer) guardBus.events else EventStream.fromValue(prevent)
    })

    router.pushState(LoginPage) // index 1
    router.pushState(SignupPage) // index 2
    router.pushState(TextPage("three")) // index 3
    defer = true

    HistorySpy.useAsync { spy =>
      HistoryProbe
        .afterPopStates(1) { spy.browserGo(-2) } // pending
        .flatMap { _ =>
          defer = false
          prevent = true
          asked = Nil
          withThrowingHistoryMethodAsync("replaceState") {
            HistoryProbe.afterPopStates(1) { dom.window.location.hash = "#section" }
          }
        }
        .map { _ =>
          asked shouldBe List(
            NavigationEvent[AppPage](TextPage("three"), LoginPage, NavigationKind.HashChange, "/hello/login#section")
          )
          withClue("both writes failed: saving the hash entry's index when it arrived, and writing the app's entry into it: ") {
            takeUnhandledErrors().map(_.getMessage) shouldBe List("Test replaceState failed", "Test replaceState failed")
          }
          spy.moves shouldBe Nil
          router.currentPageSignal.now() shouldBe TextPage("three")
          withClue("the hash entry is as the browser made it: ") {
            dom.window.location.href shouldBe (origin + "/hello/login#section")
            HistoryProbe.stateJson shouldBe "null"
          }

          withClue("the hash entry is the app's entry now, so a prevented push has nothing to undo or write: ") {
            router.pushState(SignupPage)
            spy.moves shouldBe Nil
            router.currentPageSignal.now() shouldBe TextPage("three")
            dom.window.location.href shouldBe (origin + "/hello/login#section")
            HistoryProbe.stateJson shouldBe "null"
          }

          // A push counts from the hash entry (index 2), and saves its index in it first.
          prevent = false
          router.pushState(SignupPage)
          expectCurrent(router, SignupPage, "/signup/test", navigationIndex = 3)
        }
        .flatMap { _ =>
          HistoryProbe.afterPopStates(1) { spy.browserBack() }.map { _ =>
            asked.drop(3) shouldBe List(
              NavigationEvent[AppPage](SignupPage, LoginPage, NavigationKind.Back, "/hello/login#section")
            )
            expectCurrent(router, LoginPage, "/hello/login#section", navigationIndex = 2)
            spy.moves shouldBe Nil
          }
        }
    }
  }

  it("when a hash change replaces the app's entry and the guard prevents it, writes the app's entry back") {

    // Like the test above, but the user goes back just 1 entry, so the hash entry takes the app's
    // index. Going back to that index would do nothing, and leave the browser on the hash URL.
    val guardBus = new EventBus[Boolean]
    var defer = false
    var prevent = false
    var asked = List.empty[NavigationEvent[AppPage]]
    val router = makeRouter(preventNavigation = { ev =>
      asked = asked :+ ev
      if (defer) guardBus.events else EventStream.fromValue(prevent)
    })

    router.pushState(LoginPage) // index 1
    router.pushState(SignupPage) // index 2
    val entriesBefore = HistoryProbe.length
    defer = true

    HistorySpy.useAsync { spy =>
      HistoryProbe
        .afterPopStates(1) { spy.browserBack() } // pending
        .flatMap { _ =>
          defer = false
          prevent = true
          HistoryProbe.afterPopStates(1) { dom.window.location.hash = "#section" }.map { _ =>
            asked shouldBe List(
              NavigationEvent[AppPage](LibraryPage(700), LoginPage, NavigationKind.Push, "/hello/login"),
              NavigationEvent[AppPage](LoginPage, SignupPage, NavigationKind.Push, "/signup/test"),
              NavigationEvent[AppPage](SignupPage, LoginPage, NavigationKind.Back, "/hello/login"),
              NavigationEvent[AppPage](SignupPage, LoginPage, NavigationKind.HashChange, "/hello/login#section")
            )
            spy.moves shouldBe Nil
            expectCurrent(router, SignupPage, "/signup/test", navigationIndex = 2)
            HistoryProbe.length shouldBe entriesBefore
          }
        }
        .flatMap { _ =>
          prevent = false
          HistoryProbe.afterPopStates(1) { spy.browserBack() }.map { _ =>
            expectCurrent(router, LoginPage, "/hello/login", navigationIndex = 1)
          }
        }
        .flatMap { _ =>
          HistoryProbe.afterPopStates(1) { spy.browserForward() }.map { _ =>
            asked.drop(4) shouldBe List(
              NavigationEvent[AppPage](SignupPage, LoginPage, NavigationKind.Back, "/hello/login"),
              NavigationEvent[AppPage](LoginPage, SignupPage, NavigationKind.Forward, "/signup/test")
            )
            withClue("the rewritten entry has the app's page and index: ") {
              expectCurrent(router, SignupPage, "/signup/test", navigationIndex = 2)
            }
            spy.moves shouldBe Nil
          }
        }
    }
  }

  it("when a hash change deletes the app's entry and the guard allows it, commits it, and later undoes with `history.go` again") {
    var prevent = false
    var defer = false
    val guardBus = new EventBus[Boolean]
    var asked = List.empty[NavigationEvent[AppPage]]
    val router = makeRouter(preventNavigation = { ev =>
      asked = asked :+ ev
      if (defer) guardBus.events else EventStream.fromValue(prevent)
    })

    router.pushState(LoginPage) // index 1
    router.pushState(SignupPage) // index 2
    router.pushState(TextPage("three")) // index 3
    defer = true

    HistorySpy.useAsync { spy =>
      HistoryProbe
        .afterPopStates(1) { spy.browserGo(-2) } // pending
        .flatMap { _ =>
          defer = false
          HistoryProbe.afterPopStates(1) { dom.window.location.hash = "#section" }.map { _ =>
            asked.drop(4) shouldBe List(
              NavigationEvent[AppPage](TextPage("three"), LoginPage, NavigationKind.HashChange, "/hello/login#section")
            )
            expectCurrent(router, LoginPage, "/hello/login#section", navigationIndex = 2)
            spy.moves shouldBe Nil
          }
        }
        .flatMap { _ =>
          // The app's entry exists again, so a prevented Back is undone as usual.
          prevent = true
          HistoryProbe.afterPopStates(2) { spy.browserBack() }.map { _ =>
            asked.drop(5) shouldBe List(
              NavigationEvent[AppPage](LoginPage, LoginPage, NavigationKind.Back, "/hello/login")
            )
            spy.moves shouldBe List(1)
            expectCurrent(router, LoginPage, "/hello/login#section", navigationIndex = 2)
          }
        }
    }
  }

  it("when a hash change deletes the app's entry, and a Back supersedes it and is prevented, writes the app's entry where the browser is") {

    // The app's entry stays gone when a newer navigation supersedes the hash change.
    //
    // Known and kept as is (see `Router.restoreCommittedEntry`): the router writes the app's
    // entry into the Back's entry, a real page (Signup), so the user loses that page, and the
    // hash entry stays after it. History ends up as
    //   0: Home, 1: Login, 2: TextPage("three"), 3: Signup#section
    // instead of the original 0: Home, 1: Login, 2: Signup, 3: TextPage("three").
    // This test pins the whole resulting history, so that it doesn't get worse.
    val guardBus = new EventBus[Boolean]
    var asked = List.empty[NavigationEvent[AppPage]]
    var defer = false
    val router = makeRouter(preventNavigation = { ev =>
      asked = asked :+ ev
      if (defer) guardBus.events else EventStream.fromValue(false)
    })

    router.pushState(LoginPage) // index 1
    router.pushState(SignupPage) // index 2
    router.pushState(TextPage("three")) // index 3
    defer = true

    HistorySpy.useAsync { spy =>
      HistoryProbe
        .afterPopStates(1) { spy.browserBack() } // pending, on index 2
        .flatMap { _ =>
          // Adds the hash entry at index 3, in place of the app's entry. Pending too.
          HistoryProbe.afterPopStates(1) { dom.window.location.hash = "#section" }
        }
        .flatMap { _ =>
          // Back to index 2, which supersedes the hash change. The guard prevents it.
          HistoryProbe.afterPopStates(1) { spy.browserBack() }.map { _ =>
            guardBus.emit(true)
            asked.drop(3) shouldBe List(
              NavigationEvent[AppPage](TextPage("three"), SignupPage, NavigationKind.Back, "/signup/test"),
              NavigationEvent[AppPage](TextPage("three"), SignupPage, NavigationKind.HashChange, "/signup/test#section"),
              NavigationEvent[AppPage](TextPage("three"), SignupPage, NavigationKind.Back, "/signup/test")
            )
            spy.moves shouldBe Nil
            expectCurrent(router, TextPage("three"), "/app/test/three", navigationIndex = 2)
          }
        }
        .flatMap { _ =>
          // The hash entry is still after the rewritten entry. It has the index saved when it
          // arrived, so going to it is a Forward.
          defer = false
          HistoryProbe.afterPopStates(1) { spy.browserForward() }.map { _ =>
            asked.drop(6) shouldBe List(
              NavigationEvent[AppPage](TextPage("three"), SignupPage, NavigationKind.Forward, "/signup/test#section")
            )
            expectCurrent(router, SignupPage, "/signup/test#section", navigationIndex = 3)
            spy.moves shouldBe Nil
          }
        }
        .flatMap { _ =>
          // Back from the hash entry lands on the rewritten entry: the app's old page, not
          // Signup. The plain Signup entry is gone.
          HistoryProbe.afterPopStates(1) { spy.browserBack() }.map { _ =>
            asked.drop(7) shouldBe List(
              NavigationEvent[AppPage](SignupPage, TextPage("three"), NavigationKind.Back, "/app/test/three")
            )
            expectCurrent(router, TextPage("three"), "/app/test/three", navigationIndex = 2)
            spy.moves shouldBe Nil
          }
        }
        .flatMap { _ =>
          // The entries before it are untouched.
          HistoryProbe.afterPopStates(1) { spy.browserBack() }.map { _ =>
            asked.drop(8) shouldBe List(
              NavigationEvent[AppPage](TextPage("three"), LoginPage, NavigationKind.Back, "/hello/login")
            )
            expectCurrent(router, LoginPage, "/hello/login", navigationIndex = 1)
            spy.moves shouldBe Nil
          }
        }
    }
  }

  it("saves the index of a hash change entry that a push superseded, so that Back to it is a Back") {
    var prevent = false
    var defer = false
    val guardBus = new EventBus[Boolean]
    var asked = List.empty[NavigationEvent[AppPage]]
    val router = makeRouter(preventNavigation = { ev =>
      asked = asked :+ ev
      if (defer) guardBus.events else EventStream.fromValue(prevent)
    })

    router.pushState(LoginPage) // index 1
    router.pushState(SignupPage) // index 2
    defer = true

    HistorySpy.useAsync { spy =>
      HistoryProbe
        .afterPopStates(1) { dom.window.location.hash = "#section" } // index 3, pending
        .map { _ =>
          // The push supersedes the hash change, and is allowed. The browser is on the hash
          // entry, so the push goes after it.
          defer = false
          router.pushState(TextPage("three"))
          asked.drop(2) shouldBe List(
            NavigationEvent[AppPage](SignupPage, SignupPage, NavigationKind.HashChange, "/signup/test#section"),
            NavigationEvent[AppPage](SignupPage, TextPage("three"), NavigationKind.Push, "/app/test/three")
          )
          expectCurrent(router, TextPage("three"), "/app/test/three", navigationIndex = 4)
        }
        .flatMap { _ =>
          // Back to the hash entry is a Back to index 3, so a prevented one is undone with +1.
          prevent = true
          HistoryProbe.afterPopStates(2) { spy.browserBack() }.map { _ =>
            asked.drop(4) shouldBe List(
              NavigationEvent[AppPage](TextPage("three"), SignupPage, NavigationKind.Back, "/signup/test#section")
            )
            spy.moves shouldBe List(1)
            expectCurrent(router, TextPage("three"), "/app/test/three", navigationIndex = 4)
          }
        }
        .flatMap { _ =>
          // An allowed Back commits the hash entry with its index.
          prevent = false
          spy.reset()
          HistoryProbe.afterPopStates(1) { spy.browserBack() }.map { _ =>
            spy.moves shouldBe Nil
            expectCurrent(router, SignupPage, "/signup/test#section", navigationIndex = 3)
          }
        }
    }
  }

  it("gives a push that waited for its guard while our undo landed the index after the app's entry") {

    // The push is requested after we prevented a Back, but before our undo of that Back lands.
    // The browser is still on the Back's entry then, and lands on the app's entry before the
    // push commits. The push's index must follow the entry it's actually added after, or it
    // would repeat the app's index, and a later Back to the app's entry would be ignored.
    val backGuardBus = new EventBus[Boolean]
    val pushGuardBus = new EventBus[Boolean]
    var defer = false
    val router = makeRouter(preventNavigation = { ev =>
      if (!defer) {
        EventStream.fromValue(false)
      } else if (ev.kind == NavigationKind.Back) {
        backGuardBus.events
      } else {
        pushGuardBus.events
      }
    })

    router.pushState(LoginPage) // index 1
    router.pushState(SignupPage) // index 2

    defer = true

    HistorySpy.useAsync { spy =>
      HistoryProbe
        .afterPopStates(1) { spy.browserBack() } // pending
        .flatMap { _ =>
          // The user answers "stay" in the dialog, and the app then navigates elsewhere, with
          // a guard that is slow to answer. Only our undo moves the browser.
          HistoryProbe.afterPopStates(1) {
            backGuardBus.emit(true)
            router.pushState(TextPage("x"))
          }.map { _ =>
            spy.moves shouldBe List(1)
            expectCurrent(router, SignupPage, "/signup/test", navigationIndex = 2)
          }
        }
        .flatMap { _ =>
          // Our undo has landed. The push is still pending, and is allowed now.
          pushGuardBus.emit(false)
          expectCurrent(router, TextPage("x"), "/app/test/x", navigationIndex = 3)

          defer = false
          spy.reset()
          HistoryProbe.afterPopStates(1) { spy.browserBack() }.map { _ =>
            expectCurrent(router, SignupPage, "/signup/test", navigationIndex = 2)
            spy.moves shouldBe Nil
          }
        }
    }
  }

  it("does not undo twice when it prevents another navigation before its first undo lands") {

    val backGuardBus = new EventBus[Boolean]
    var deferBack = false
    var preventPush = false
    val router = makeRouter(preventNavigation = { ev =>
      if (ev.kind == NavigationKind.Back && deferBack) {
        backGuardBus.events
      } else {
        EventStream.fromValue(ev.kind == NavigationKind.Push && preventPush)
      }
    })

    router.pushState(LoginPage) // index 1
    router.pushState(SignupPage) // index 2
    router.pushState(TextPage("c")) // index 3

    HistorySpy.useAsync { spy =>
      HistoryProbe
        .afterPopStates(1) { spy.browserBack() } // allowed, so there's an entry to overshoot to
        .map { _ =>
          expectCurrent(router, SignupPage, "/signup/test", navigationIndex = 2)
        }
        .flatMap { _ =>
          deferBack = true
          HistoryProbe.afterPopStates(1) { spy.browserBack() } // pending
        }
        .flatMap { _ =>
          // We prevent the Back, and then a push, before the undo of the Back lands. The push
          // added no entry, and the undo already on its way takes the browser home, so there
          // is nothing more to undo.
          preventPush = true
          HistoryProbe.afterPopStates(1) {
            backGuardBus.emit(true)
            router.pushState(LibraryPage(100))
          }.map { _ =>
            spy.moves shouldBe List(1)
            expectCurrent(router, SignupPage, "/signup/test", navigationIndex = 2)
          }
        }
    }
  }

  List(false, true).foreach { preventHash =>
    val outcome = if (preventHash) "prevents it, and writes the app's entry into the hash entry" else "allows it, and commits it"
    it(s"when a hash change cancels our undo and deletes the app's entry, the guard $outcome, and nothing waits for the undo") {

      // The browser cancels a history.go that's on its way when a hash change adds an entry (see
      // HistoryEventsSpec). Here the hash change also deletes the go's target, the app's entry.
      // The hash change's own popstate ends `undoInFlight`, so a later push doesn't wait for an
      // undo that will never land.
      val backGuardBus = new EventBus[Boolean]
      var deferBack = false
      var asked = List.empty[NavigationEvent[AppPage]]
      val router = makeRouter(preventNavigation = { ev =>
        asked = asked :+ ev
        if (ev.kind == NavigationKind.Back && deferBack) {
          backGuardBus.events
        } else {
          EventStream.fromValue(ev.kind == NavigationKind.HashChange && preventHash)
        }
      })

      router.pushState(LoginPage) // index 1
      router.pushState(SignupPage) // index 2
      router.pushState(TextPage("three")) // index 3
      deferBack = true

      HistorySpy.useAsync { spy =>
        HistoryProbe
          .afterPopStates(1) { spy.browserGo(-2) } // to index 1, pending
          .flatMap { _ =>
            // The guard prevents the Back, so we undo with go(2). Before it lands, the user
            // clicks a `#link`: the hash entry takes index 2, after entry 1, and replaces entries
            // 2 and 3. The only popstate is the hash change's.
            HistoryProbe.afterPopStates(1) {
              backGuardBus.emit(true)
              dom.window.location.hash = "#section"
            }.map { _ =>
              spy.moves shouldBe List(2)
              asked.drop(3) shouldBe List(
                NavigationEvent[AppPage](TextPage("three"), LoginPage, NavigationKind.Back, "/hello/login"),
                NavigationEvent[AppPage](TextPage("three"), LoginPage, NavigationKind.HashChange, "/hello/login#section")
              )
              if (preventHash) {
                expectCurrent(router, TextPage("three"), "/app/test/three", navigationIndex = 2)
              } else {
                expectCurrent(router, LoginPage, "/hello/login#section", navigationIndex = 2)
              }
            }
          }
          .flatMap { _ =>
            // Nothing waits for the cancelled undo: the push commits right away.
            deferBack = false
            val fromPage = if (preventHash) TextPage("three") else LoginPage
            router.pushState(TextPage("after"))
            asked.drop(5) shouldBe List(
              NavigationEvent[AppPage](fromPage, TextPage("after"), NavigationKind.Push, "/app/test/after")
            )
            expectCurrent(router, TextPage("after"), "/app/test/after", navigationIndex = 3)
            spy.moves shouldBe List(2)
            // Back from the pushed entry is the hash entry, with the app's entry written into it
            // if the guard prevented the hash change.
            HistoryProbe.afterPopStates(1) { spy.browserBack() }.map { _ =>
              asked.drop(6) shouldBe List(
                if (preventHash) {
                  NavigationEvent[AppPage](TextPage("after"), TextPage("three"), NavigationKind.Back, "/app/test/three")
                } else {
                  NavigationEvent[AppPage](TextPage("after"), LoginPage, NavigationKind.Back, "/hello/login#section")
                }
              )
              if (preventHash) {
                expectCurrent(router, TextPage("three"), "/app/test/three", navigationIndex = 2)
              } else {
                expectCurrent(router, LoginPage, "/hello/login#section", navigationIndex = 2)
              }
              spy.moves shouldBe List(2)
            }
          }
      }
    }
  }

  it("waits for its undo to land before it commits a push that the guard allows right away") {

    // The app pushes before our undo of a prevented Back lands. If the router pushed right away,
    // the new entry would go after the Back's entry, replacing the app's entry, and Chrome would
    // drop our undo. So the push waits until the browser is back on the app's entry.
    val backGuardBus = new EventBus[Boolean]
    var deferBack = false
    var asked = List.empty[NavigationEvent[AppPage]]
    val router = makeRouter(preventNavigation = { ev =>
      asked = asked :+ ev
      if (ev.kind == NavigationKind.Back && deferBack) backGuardBus.events else EventStream.fromValue(false)
    })

    router.pushState(LoginPage) // index 1
    router.pushState(SignupPage) // index 2

    deferBack = true

    HistorySpy.useAsync { spy =>
      HistoryProbe
        .afterPopStates(1) { spy.browserBack() } // pending
        .flatMap { _ =>
          asked = Nil
          val lengthBefore = HistoryProbe.length
          HistoryProbe.afterPopStates(1) {
            backGuardBus.emit(true)
            router.pushState(TextPage("x"))
            withClue("the allowed push waits for the undo: ") {
              router.currentPageSignal.now() shouldBe SignupPage
            }
          }.map { _ =>
            spy.moves shouldBe List(1)
            withClue("the guard is asked once, about the push: ") {
              asked shouldBe List(
                NavigationEvent[AppPage](SignupPage, TextPage("x"), NavigationKind.Push, "/app/test/x")
              )
            }
            expectCurrent(router, TextPage("x"), "/app/test/x", navigationIndex = 3)
            HistoryProbe.length shouldBe (lengthBefore + 1)
          }
        }
        .flatMap { _ =>
          // Back from the new entry goes to the app's old entry, which is still there.
          spy.reset()
          deferBack = false
          HistoryProbe.afterPopStates(1) { spy.browserBack() }.map { _ =>
            expectCurrent(router, SignupPage, "/signup/test", navigationIndex = 2)
            spy.moves shouldBe Nil
          }
        }
    }
  }

  it("waits for its undo to land before it commits a replace that the guard allows right away") {

    // If the router replaced right away, it would write into the Back's entry, not the app's.
    // Then our undo would land on the app's old entry, and look like a Forward that the user
    // never made.
    val backGuardBus = new EventBus[Boolean]
    var deferBack = false
    var asked = List.empty[NavigationEvent[AppPage]]
    val router = makeRouter(preventNavigation = { ev =>
      asked = asked :+ ev
      if (ev.kind == NavigationKind.Back && deferBack) backGuardBus.events else EventStream.fromValue(false)
    })

    router.pushState(LoginPage) // index 1
    router.pushState(SignupPage) // index 2

    deferBack = true

    HistorySpy.useAsync { spy =>
      HistoryProbe
        .afterPopStates(1) { spy.browserBack() } // pending
        .flatMap { _ =>
          asked = Nil
          val lengthBefore = HistoryProbe.length
          HistoryProbe.afterPopStates(1) {
            backGuardBus.emit(true)
            router.replaceState(TextPage("x"))
            withClue("the allowed replace waits for the undo: ") {
              router.currentPageSignal.now() shouldBe SignupPage
              dom.window.location.href shouldBe (origin + "/hello/login")
            }
          }.map { _ =>
            spy.moves shouldBe List(1)
            withClue("the guard is asked once, about the replace: ") {
              asked shouldBe List(
                NavigationEvent[AppPage](SignupPage, TextPage("x"), NavigationKind.Replace, "/app/test/x")
              )
            }
            expectCurrent(router, TextPage("x"), "/app/test/x", navigationIndex = 2)
            HistoryProbe.length shouldBe lengthBefore
          }
        }
        .flatMap { _ =>
          // The Back's entry was not touched.
          spy.reset()
          deferBack = false
          HistoryProbe.afterPopStates(1) { spy.browserBack() }.map { _ =>
            expectCurrent(router, LoginPage, "/hello/login", navigationIndex = 1)
            spy.moves shouldBe Nil
          }
        }
    }
  }
}
