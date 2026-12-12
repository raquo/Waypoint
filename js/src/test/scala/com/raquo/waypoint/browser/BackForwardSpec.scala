package com.raquo.waypoint.browser

import com.raquo.airstream.core.AirstreamError
import com.raquo.laminar.api.L._
import com.raquo.waypoint.fixtures.{HistoryProbe, HistorySpy}
import com.raquo.waypoint.fixtures.AppPage._
import com.raquo.waypoint.navigation.NavigationKind
import org.scalajs.dom

import scala.collection.mutable

/** Back / Forward between our own entries: committed when allowed, undone when prevented.
  *
  * See [[BrowserNavigationSpec]] for how these tests work.
  */
class BackForwardSpec extends BrowserNavigationSpec {

  it("commits a real Back and a real Forward navigation, without undoing anything") {

    var kinds = List.empty[NavigationKind]
    val router = makeRouter(preventNavigation = { ev =>
      kinds = kinds :+ ev.kind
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
          kinds shouldBe List(NavigationKind.Push, NavigationKind.Push, NavigationKind.Back)
          withClue("an allowed navigation must not be undone: ") {
            spy.moves shouldBe Nil
          }
        }
        .flatMap { _ =>
          HistoryProbe.afterPopStates(1) { spy.browserForward() }.map { _ =>
            expectCurrent(router, SignupPage, "/signup/test", navigationIndex = 2)
            kinds.lastOption shouldBe Some(NavigationKind.Forward)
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
    var kinds = List.empty[NavigationKind]
    val router = makeRouter(preventNavigation = { ev =>
      kinds = kinds :+ ev.kind
      EventStream.fromValue(false)
    })

    router.pushState(LibraryPage(700)) // index 1, same URL as index 0

    expectCurrent(router, LibraryPage(700), "/app/library/700", navigationIndex = 1)

    HistorySpy.useAsync { spy =>
      HistoryProbe
        .afterPopStates(1) { spy.browserBack() }
        .map { _ =>
          expectCurrent(router, LibraryPage(700), "/app/library/700", navigationIndex = 0)
          kinds.lastOption shouldBe Some(NavigationKind.Back)
        }
        .flatMap { _ =>
          HistoryProbe.afterPopStates(1) { spy.browserForward() }.map { _ =>
            expectCurrent(router, LibraryPage(700), "/app/library/700", navigationIndex = 1)
            kinds.lastOption shouldBe Some(NavigationKind.Forward)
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

    // `history.go(0)` reloads the document — wiping out this whole test run, not just failing
    // this test — so a prevented navigation already at the committed entry must skip its undo
    // entirely. Two entries stamped with the same index is what makes that happen.
    var prevent = false
    val router = makeRouter(preventNavigation = _ => EventStream.fromValue(prevent))

    router.pushState(LoginPage) // committed index 1

    dom.window.history.pushState(s"1|${serializePage(SignupPage)}", "", "/signup/test")

    HistorySpy.useAsync { spy =>
      prevent = true
      HistoryProbe.afterPopStates(1) { spy.browserBack() }.map { _ =>
        withClue("there is no distance to undo, so nothing should have been requested: ") {
          spy.moves shouldBe Nil
        }
        router.currentPageSignal.now() shouldBe LoginPage
      }
    }
  }

  it("completes a Back to a page whose title fails, reports the error, and keeps the current title") {

    val unhandledErrors = mutable.Buffer[Throwable]()
    val errorCallback = (e: Throwable) => { unhandledErrors += e; () }

    AirstreamError.registerUnhandledErrorCallback(errorCallback)
    AirstreamError.unregisterUnhandledErrorCallback(AirstreamError.consoleErrorCallback)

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
    unhandledErrors.clear()

    HistorySpy.useAsync { spy =>
      HistoryProbe
        .afterPopStates(1) { spy.browserBack() }
        .map { _ =>
          expectCurrent(router, LoginPage, "/hello/login", navigationIndex = 1)
          dom.document.title shouldBe "SignupPage"
          unhandledErrors.map(_.getMessage) shouldBe List("Test title failed for LoginPage")
          spy.moves shouldBe Nil
        }
    }.transform { res =>
      AirstreamError.registerUnhandledErrorCallback(AirstreamError.consoleErrorCallback)
      AirstreamError.unregisterUnhandledErrorCallback(errorCallback)
      res
    }
  }
}
