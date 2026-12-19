package com.raquo.waypoint.browser

import com.raquo.laminar.api.L._
import com.raquo.waypoint.NavigationEvent
import com.raquo.waypoint.fixtures.{AppPage, HistoryProbe, HistorySpy}
import com.raquo.waypoint.fixtures.AppPage._
import com.raquo.waypoint.navigation.NavigationKind
import org.scalajs.dom

import scala.scalajs.js

/** Back / Forward between our own entries: committed when allowed, undone when prevented.
  *
  * See [[BrowserNavigationSpec]] for how these tests work.
  */
class BackForwardSpec extends BrowserNavigationSpec {

  it("commits a real Back and a real Forward navigation, without undoing anything") {

    var asked = List.empty[NavigationEvent[AppPage]]
    val router = makeRouter(preventNavigation = { ev =>
      asked = asked :+ ev
      EventStream.fromValue(false) // allow everything
    })

    router.pushState(LoginPage) // index 1
    router.pushState(SignupPage) // index 2
    expectCurrent(router, SignupPage, "/signup/test", navigationIndex = 2)

    HistorySpy.useAsync { spy =>
      HistoryProbe
        .afterPopStates(1) { spy.browserBack() }
        .map { _ =>
          expectCurrent(router, LoginPage, "/hello/login", navigationIndex = 1)
          asked shouldBe List(
            NavigationEvent[AppPage](LibraryPage(700), LoginPage, NavigationKind.Push, "/hello/login"),
            NavigationEvent[AppPage](LoginPage, SignupPage, NavigationKind.Push, "/signup/test"),
            NavigationEvent[AppPage](SignupPage, LoginPage, NavigationKind.Back, "/hello/login")
          )
          withClue("an allowed navigation must not be undone: ") {
            spy.moves shouldBe Nil
          }
        }
        .flatMap { _ =>
          HistoryProbe.afterPopStates(1) { spy.browserForward() }.map { _ =>
            expectCurrent(router, SignupPage, "/signup/test", navigationIndex = 2)
            asked.drop(3) shouldBe List(
              NavigationEvent[AppPage](LoginPage, SignupPage, NavigationKind.Forward, "/signup/test")
            )
            withClue("an allowed navigation must not be undone: ") {
              spy.moves shouldBe Nil
            }
          }
        }
    }
  }

  it("tells a Back from a Forward between two history entries that have the same URL") {

    // This is the whole reason the router stamps a sequential index into every history entry:
    // the URL alone can not say which direction the browser moved in.
    var asked = List.empty[NavigationEvent[AppPage]]
    val router = makeRouter(preventNavigation = { ev =>
      asked = asked :+ ev
      EventStream.fromValue(false)
    })

    router.pushState(LibraryPage(700)) // index 1, same URL as index 0

    expectCurrent(router, LibraryPage(700), "/app/library/700", navigationIndex = 1)

    HistorySpy.useAsync { spy =>
      HistoryProbe
        .afterPopStates(1) { spy.browserBack() }
        .map { _ =>
          expectCurrent(router, LibraryPage(700), "/app/library/700", navigationIndex = 0)
          asked shouldBe List(
            NavigationEvent[AppPage](LibraryPage(700), LibraryPage(700), NavigationKind.Push, "/app/library/700"),
            NavigationEvent[AppPage](LibraryPage(700), LibraryPage(700), NavigationKind.Back, "/app/library/700")
          )
        }
        .flatMap { _ =>
          HistoryProbe.afterPopStates(1) { spy.browserForward() }.map { _ =>
            expectCurrent(router, LibraryPage(700), "/app/library/700", navigationIndex = 1)
            asked.drop(2) shouldBe List(
              NavigationEvent[AppPage](LibraryPage(700), LibraryPage(700), NavigationKind.Forward, "/app/library/700")
            )
          }
        }
    }
  }

  it("prevents a real Back navigation, undoes it by going forward, and allows a later Back") {

    var prevent = false
    val router = makeRouter(preventNavigation = _ => EventStream.fromValue(prevent))

    router.pushState(LoginPage) // index 1
    router.pushState(SignupPage) // index 2
    expectCurrent(router, SignupPage, "/signup/test", navigationIndex = 2)

    HistorySpy.useAsync { spy =>
      prevent = true

      // The browser performs the Back itself and only then tells the router, so "preventing" it
      // really means navigating forward again. Hence two popstate events: the Back itself, and
      // the router's undo of it (recognized and swallowed as its own undo).
      HistoryProbe
        .afterPopStates(2) { spy.browserBack() }
        .map { _ =>
          withClue("a prevented Back must be undone by going one entry forward: ") {
            spy.moves shouldBe List(1)
          }
          // The URL briefly showed /hello/login, and is now back where it started.
          expectCurrent(router, SignupPage, "/signup/test", navigationIndex = 2)
        }
        .flatMap { _ =>
          // The undo did not leave the router wedged: with the guard lifted, the very same Back
          // navigation now goes through. (The router swallowed the undo's popstate, and nothing
          // else.)
          prevent = false
          spy.reset()
          HistoryProbe.afterPopStates(1) { spy.browserBack() }.map { _ =>
            expectCurrent(router, LoginPage, "/hello/login", navigationIndex = 1)
            withClue("an allowed navigation must not be undone: ") {
              spy.moves shouldBe Nil
            }
          }
        }
        .map { _ =>
          // The router's own index bookkeeping survived the undo, too: the next pushState
          // continues from index 1, not from the index the prevented navigation aimed at.
          router.pushState(TextPage("after"))
          expectCurrent(router, TextPage("after"), "/app/test/after", navigationIndex = 2)
        }
    }
  }

  it("prevents a real Forward navigation, undoes it by going back, and allows a later Forward") {

    var prevent = false
    val router = makeRouter(preventNavigation = _ => EventStream.fromValue(prevent))

    router.pushState(LoginPage) // index 1
    router.pushState(SignupPage) // index 2

    HistorySpy.useAsync { spy =>
      HistoryProbe
        .afterPopStates(1) { spy.browserBack() } // allowed, so that there is something to go forward to
        .map { _ =>
          expectCurrent(router, LoginPage, "/hello/login", navigationIndex = 1)
        }
        .flatMap { _ =>
          prevent = true
          spy.reset()
          HistoryProbe.afterPopStates(2) { spy.browserForward() }.map { _ =>
            withClue("a prevented Forward must be undone by going one entry back: ") {
              spy.moves shouldBe List(-1)
            }
            expectCurrent(router, LoginPage, "/hello/login", navigationIndex = 1)
          }
        }
        .flatMap { _ =>
          prevent = false
          spy.reset()
          HistoryProbe.afterPopStates(1) { spy.browserForward() }.map { _ =>
            expectCurrent(router, SignupPage, "/signup/test", navigationIndex = 2)
            withClue("an allowed navigation must not be undone: ") {
              spy.moves shouldBe Nil
            }
          }
        }
    }
  }

  it("undoes a prevented multi-entry jump in a single move") {

    // A user can jump several entries at once from the browser's Back-button menu, arriving as
    // one popstate landing far from the app. Undoing it must cover the whole distance: stepping
    // back one at a time would get home too, but by treating each intermediate entry as a fresh
    // navigation — consulting the guard, so potentially prompting the user, once per entry.
    var prevent = false
    var guardCalls = 0
    val router = makeRouter(preventNavigation = { _ =>
      guardCalls += 1
      EventStream.fromValue(prevent)
    })

    router.pushState(LoginPage) // index 1
    router.pushState(SignupPage) // index 2
    router.pushState(TextPage("c")) // index 3

    expectCurrent(router, TextPage("c"), "/app/test/c", navigationIndex = 3)

    HistorySpy.useAsync { spy =>
      prevent = true
      guardCalls = 0
      HistoryProbe
        .afterPopStates(2) { spy.browserGo(-3) } // the jump, and the router's undo of it
        .map { _ =>
          withClue("the undo must cover the whole distance in one move: ") {
            spy.moves shouldBe List(3)
          }
          withClue("and must not re-ask the guard about the entries it passes over: ") {
            guardCalls shouldBe 1
          }
          expectCurrent(router, TextPage("c"), "/app/test/c", navigationIndex = 3)
        }
    }
  }

  it("never asks the browser to move by zero, which would reload the page") {

    // `history.go(0)` reloads the document, which kills this whole test run, not just this test.
    // So when a navigation is prevented and the browser is already on the entry the app is on,
    // the router must not try to undo anything. A prevented `pushState` is the usual case: it
    // never moved the browser.
    val router = makeRouter(preventNavigation = _ => EventStream.fromValue(true))

    HistorySpy.use { spy =>
      router.pushState(LoginPage)
      withClue("there is no distance to undo, so nothing should have been requested: ") {
        spy.moves shouldBe Nil
      }
      expectCurrent(router, LibraryPage(700), "/app/library/700", navigationIndex = 0)
    }
  }

  it("does not ask the guard when Back returns to the entry the app is on") {

    // E.g. other code, such as a dialog library, added an entry with `history.pushState`, so
    // that Back closes the dialog. Back then returns to the entry the app is on, so there is no
    // page to go to.
    var asked = List.empty[NavigationEvent[AppPage]]
    val router = makeRouter(preventNavigation = { ev =>
      asked = asked :+ ev
      EventStream.fromValue(true)
    })

    router.pushState(LoginPage) // prevented, so the app stays on index 0
    asked shouldBe List(
      NavigationEvent[AppPage](LibraryPage(700), LoginPage, NavigationKind.Push, "/hello/login")
    )
    asked = Nil
    dom.window.history.pushState("modal", "", "/hello/login")

    HistorySpy.useAsync { spy =>
      HistoryProbe.afterPopStates(1) { spy.browserBack() }.map { _ =>
        asked shouldBe Nil
        spy.moves shouldBe Nil
        expectCurrent(router, LibraryPage(700), "/app/library/700", navigationIndex = 0)
      }
    }
  }

  it("cancels a pending Back without asking the guard again when Forward returns to the entry the app is on") {

    val guardBus = new EventBus[Boolean]
    var asked = List.empty[NavigationEvent[AppPage]]
    val router = makeRouter(preventNavigation = { ev =>
      asked = asked :+ ev
      guardBus.events
    })

    router.pushState(LoginPage) // index 1
    guardBus.emit(false)
    expectCurrent(router, LoginPage, "/hello/login", navigationIndex = 1)
    asked shouldBe List(
      NavigationEvent[AppPage](LibraryPage(700), LoginPage, NavigationKind.Push, "/hello/login")
    )
    asked = Nil

    HistorySpy.useAsync { spy =>
      HistoryProbe
        .afterPopStates(1) { spy.browserBack() }
        .flatMap { _ =>
          asked shouldBe List( // pending
            NavigationEvent[AppPage](LoginPage, LibraryPage(700), NavigationKind.Back, "/app/library/700")
          )
          HistoryProbe.afterPopStates(1) { spy.browserForward() }
        }
        .map { _ =>
          withClue("returning to the entry the app is on is not a navigation: ") {
            asked shouldBe List(
              NavigationEvent[AppPage](LoginPage, LibraryPage(700), NavigationKind.Back, "/app/library/700")
            )
          }
          expectCurrent(router, LoginPage, "/hello/login", navigationIndex = 1)

          // The Back is no longer pending, so its late answer does nothing.
          guardBus.emit(false)
          expectCurrent(router, LoginPage, "/hello/login", navigationIndex = 1)
          spy.moves shouldBe Nil

          // The router still knows where the browser is.
          router.pushState(SignupPage)
          asked.drop(1) shouldBe List(
            NavigationEvent[AppPage](LoginPage, SignupPage, NavigationKind.Push, "/signup/test")
          )
          guardBus.emit(false)
          expectCurrent(router, SignupPage, "/signup/test", navigationIndex = 2)
        }
    }
  }

  it("completes a Back to a page whose title fails, reports the error, and keeps the current title") {

    val router = makeRouter(getPageTitle = { page =>
      if (page == LoginPage) {
        throw new Exception("Test title failed for LoginPage")
      } else {
        page.toString
      }
    })

    router.pushState(LoginPage) // index 1
    router.pushState(SignupPage) // index 2
    dom.document.title shouldBe "SignupPage"
    takeUnhandledErrors().map(_.getMessage) shouldBe List("Test title failed for LoginPage") // from the push

    HistorySpy.useAsync { spy =>
      HistoryProbe
        .afterPopStates(1) { spy.browserBack() }
        .map { _ =>
          expectCurrent(router, LoginPage, "/hello/login", navigationIndex = 1)
          dom.document.title shouldBe "SignupPage"
          takeUnhandledErrors().map(_.getMessage) shouldBe List("Test title failed for LoginPage")
          spy.moves shouldBe Nil
        }
    }
  }

  it("if replaceState throws while it commits an allowed Back, reports the error, and still follows the browser") {

    // The browser is already on the entry, so the router commits it even if it can't write it.
    val router = makeRouter()
    router.pushState(LoginPage) // index 1
    router.pushState(SignupPage) // index 2

    HistorySpy.useAsync { spy =>
      withThrowingHistoryMethodAsync("replaceState") {
        HistoryProbe.afterPopStates(1) { spy.browserBack() }
      }.map { _ =>
        takeUnhandledErrors().map(_.getMessage) shouldBe List("Test replaceState failed")
        withClue("the entry keeps the state saved when it was pushed: ") {
          expectCurrent(router, LoginPage, "/hello/login", navigationIndex = 1)
        }
        dom.document.title shouldBe "LoginPage"
        spy.moves shouldBe Nil
      }.flatMap { _ =>
        HistoryProbe.afterPopStates(1) { spy.browserForward() }.map { _ =>
          expectCurrent(router, SignupPage, "/signup/test", navigationIndex = 2)
          spy.moves shouldBe Nil
        }
      }
    }
  }

  it("does not get the page title for a Back that the guard prevents") {

    var prevent = false
    val router = makeRouter(
      preventNavigation = _ => EventStream.fromValue(prevent),
      getPageTitle = { page =>
        if (page == LoginPage && prevent) {
          throw new Exception("Test title failed for LoginPage")
        } else {
          page.toString
        }
      }
    )

    router.pushState(LoginPage) // index 1
    router.pushState(SignupPage) // index 2

    HistorySpy.useAsync { spy =>
      prevent = true
      HistoryProbe
        .afterPopStates(2) { spy.browserBack() }
        .map { _ =>
          spy.moves shouldBe List(1)
          expectCurrent(router, SignupPage, "/signup/test", navigationIndex = 2)
          dom.document.title shouldBe "SignupPage"
          takeUnhandledErrors() shouldBe Nil
        }
    }
  }

  it("if replaceState threw on initial load, the next push saves the index in the initial entry, so going Back to it is a Back") {

    // Without our index, the initial entry would look like a new hash change entry when we go
    // Back to it.
    var asked = List.empty[NavigationEvent[AppPage]]
    val router = withThrowingHistoryMethod("replaceState") {
      makeRouter(
        initialRelativeUrl = "/hello/login",
        preventNavigation = { ev =>
          asked = asked :+ ev
          EventStream.fromValue(false)
        }
      )
    }
    takeUnhandledErrors().map(_.getMessage) shouldBe List("Test replaceState failed")
    HistoryProbe.state shouldBe (null: js.Any)

    router.pushState(SignupPage) // index 1, and index 0 saved in the initial entry
    expectCurrent(router, SignupPage, "/signup/test", navigationIndex = 1)

    HistorySpy.useAsync { spy =>
      HistoryProbe.afterPopStates(1) { spy.browserBack() }.map { _ =>
        asked shouldBe List(
          NavigationEvent[AppPage](LoginPage, SignupPage, NavigationKind.Push, "/signup/test"),
          NavigationEvent[AppPage](SignupPage, LoginPage, NavigationKind.Back, "/hello/login")
        )
        withClue("the Back's commit saves the page in the initial entry: ") {
          expectCurrent(router, LoginPage, "/hello/login", navigationIndex = 0)
        }
        spy.moves shouldBe Nil
      }
    }
  }
}
