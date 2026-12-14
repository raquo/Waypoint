package com.raquo.waypoint.browser

import com.raquo.laminar.api.L._
import com.raquo.waypoint.NavigationEvent
import com.raquo.waypoint.fixtures.{AppPage, HistoryProbe, HistorySpy}
import com.raquo.waypoint.fixtures.AppPage._
import com.raquo.waypoint.navigation.NavigationKind

/** After a reload, the page loads on a history entry that already has our index, with more of
  * our entries before / after it. Back / Forward to those entries fires popstate in the
  * reloaded page, so the router must keep the current entry's index to compare with them.
  *
  * We can't reload the page that runs these tests, so `reloadRouter` simulates a reload: we
  * kill the first router, and create a new one on the current history entry. This is a mock,
  * and it does not cover everything a real reload does. See `reloadRouter` for its limitations.
  *
  * See [[BrowserNavigationSpec]] for how these tests work.
  */
class ReloadSpec extends BrowserNavigationSpec {

  it("keeps a reloaded entry's index, so it tells Back from Forward after a reload") {

    val firstPageOwner = newOwner()
    val first = makeRouter(owner = firstPageOwner)
    first.pushState(LoginPage) // index 1
    first.pushState(SignupPage) // index 2
    first.pushState(TextPage("c")) // index 3

    var asked = List.empty[NavigationEvent[AppPage]]

    HistorySpy.useAsync { spy =>
      HistoryProbe
        .afterPopStates(1) { spy.browserBack() }
        .map { _ =>
          expectCurrent(first, SignupPage, "/signup/test", navigationIndex = 2)
          firstPageOwner.killSubscriptions()
          val router = reloadRouter(
            preventNavigation = { ev =>
              asked = asked :+ ev
              EventStream.fromValue(false) // allow everything
            }
          )
          withClue("a reload must keep the index the entry already carries: ") {
            expectCurrent(router, SignupPage, "/signup/test", navigationIndex = 2)
          }
          router
        }
        .flatMap { router =>
          HistoryProbe.afterPopStates(1) { spy.browserBack() }.map { _ =>
            asked shouldBe List(
              NavigationEvent[AppPage](SignupPage, LoginPage, NavigationKind.Back, "/hello/login")
            )
            expectCurrent(router, LoginPage, "/hello/login", navigationIndex = 1)
            router
          }
        }
        .flatMap { router =>
          HistoryProbe.afterPopStates(1) { spy.browserForward() }.map { _ =>
            asked shouldBe List(
              NavigationEvent[AppPage](SignupPage, LoginPage, NavigationKind.Back, "/hello/login"),
              NavigationEvent[AppPage](LoginPage, SignupPage, NavigationKind.Forward, "/signup/test")
            )
            expectCurrent(router, SignupPage, "/signup/test", navigationIndex = 2)
            router
          }
        }
        .flatMap { router =>
          HistoryProbe.afterPopStates(1) { spy.browserForward() }.map { _ =>
            asked shouldBe List(
              NavigationEvent[AppPage](SignupPage, LoginPage, NavigationKind.Back, "/hello/login"),
              NavigationEvent[AppPage](LoginPage, SignupPage, NavigationKind.Forward, "/signup/test"),
              NavigationEvent[AppPage](SignupPage, TextPage("c"), NavigationKind.Forward, "/app/test/c")
            )
            expectCurrent(router, TextPage("c"), "/app/test/c", navigationIndex = 3)
            withClue("allowed navigations must not be undone: ") {
              spy.moves shouldBe Nil
            }
          }
        }
    }
  }

  it("continues numbering from the reloaded entry when pushing after a reload") {

    val firstPageOwner = newOwner()
    val first = makeRouter(owner = firstPageOwner)
    first.pushState(LoginPage) // index 1
    first.pushState(SignupPage) // index 2
    first.pushState(TextPage("c")) // index 3

    var asked = List.empty[NavigationEvent[AppPage]]

    HistorySpy.useAsync { spy =>
      HistoryProbe
        .afterPopStates(1) { spy.browserBack() }
        .map { _ =>
          firstPageOwner.killSubscriptions()
          val router = reloadRouter(
            preventNavigation = { ev =>
              asked = asked :+ ev
              EventStream.fromValue(false)
            }
          )
          // The browser discards the old index 3 entry, since we push after index 2.
          router.pushState(TextPage("new"))
          expectCurrent(router, TextPage("new"), "/app/test/new", navigationIndex = 3)
          router
        }
        .flatMap { router =>
          HistoryProbe.afterPopStates(1) { spy.browserBack() }.map { _ =>
            asked shouldBe List(
              NavigationEvent[AppPage](SignupPage, TextPage("new"), NavigationKind.Push, "/app/test/new"),
              NavigationEvent[AppPage](TextPage("new"), SignupPage, NavigationKind.Back, "/signup/test")
            )
            expectCurrent(router, SignupPage, "/signup/test", navigationIndex = 2)
            spy.moves shouldBe Nil
          }
        }
    }
  }

  it("undoes a prevented Back after a reload by going one entry forward") {

    val firstPageOwner = newOwner()
    val first = makeRouter(owner = firstPageOwner)
    first.pushState(LoginPage) // index 1
    first.pushState(SignupPage) // index 2
    first.pushState(TextPage("c")) // index 3

    var prevent = false
    var asked = List.empty[NavigationEvent[AppPage]]

    HistorySpy.useAsync { spy =>
      HistoryProbe
        .afterPopStates(1) { spy.browserBack() }
        .map { _ =>
          firstPageOwner.killSubscriptions()
          reloadRouter(
            preventNavigation = { ev =>
              asked = asked :+ ev
              EventStream.fromValue(prevent)
            }
          )
        }
        .flatMap { router =>
          prevent = true
          HistoryProbe.afterPopStates(2) { spy.browserBack() }.map { _ =>
            asked shouldBe List(
              NavigationEvent[AppPage](SignupPage, LoginPage, NavigationKind.Back, "/hello/login")
            )
            withClue("a prevented Back must be undone by going one entry forward: ") {
              spy.moves shouldBe List(1)
            }
            expectCurrent(router, SignupPage, "/signup/test", navigationIndex = 2)
            router
          }
        }
        .flatMap { router =>
          prevent = false
          spy.reset()
          HistoryProbe.afterPopStates(1) { spy.browserBack() }.map { _ =>
            withClue("our own undo must not have asked the guard: ") {
              asked shouldBe List(
                NavigationEvent[AppPage](SignupPage, LoginPage, NavigationKind.Back, "/hello/login"),
                NavigationEvent[AppPage](SignupPage, LoginPage, NavigationKind.Back, "/hello/login")
              )
            }
            expectCurrent(router, LoginPage, "/hello/login", navigationIndex = 1)
            spy.moves shouldBe Nil
          }
        }
    }
  }

  it("undoes a prevented Forward after a reload by going one entry back") {

    val firstPageOwner = newOwner()
    val first = makeRouter(owner = firstPageOwner)
    first.pushState(LoginPage) // index 1
    first.pushState(SignupPage) // index 2
    first.pushState(TextPage("c")) // index 3

    var prevent = false
    var asked = List.empty[NavigationEvent[AppPage]]

    HistorySpy.useAsync { spy =>
      HistoryProbe
        .afterPopStatesSettle() { spy.browserBack(); spy.browserBack() }
        .map { _ =>
          expectCurrent(first, LoginPage, "/hello/login", navigationIndex = 1)
          firstPageOwner.killSubscriptions()
          reloadRouter(
            preventNavigation = { ev =>
              asked = asked :+ ev
              EventStream.fromValue(prevent)
            }
          )
        }
        .flatMap { router =>
          prevent = true
          HistoryProbe.afterPopStates(2) { spy.browserForward() }.map { _ =>
            asked shouldBe List(
              NavigationEvent[AppPage](LoginPage, SignupPage, NavigationKind.Forward, "/signup/test")
            )
            withClue("a prevented Forward must be undone by going one entry back: ") {
              spy.moves shouldBe List(-1)
            }
            expectCurrent(router, LoginPage, "/hello/login", navigationIndex = 1)
          }
        }
    }
  }

  it("undoes a prevented multi-entry jump after a reload in a single move of the right size") {

    // To undo, the router moves the browser by (committed index - browser index). If the
    // indexes are wrong, it moves the wrong distance or direction, possibly out of the app.
    val firstPageOwner = newOwner()
    val first = makeRouter(owner = firstPageOwner)
    first.pushState(LoginPage) // index 1
    first.pushState(SignupPage) // index 2
    first.pushState(TextPage("c")) // index 3

    firstPageOwner.killSubscriptions()

    var prevent = false
    var asked = List.empty[NavigationEvent[AppPage]]
    val router = reloadRouter(
      preventNavigation = { ev =>
        asked = asked :+ ev
        EventStream.fromValue(prevent)
      }
    )
    expectCurrent(router, TextPage("c"), "/app/test/c", navigationIndex = 3)

    HistorySpy.useAsync { spy =>
      prevent = true
      HistoryProbe.afterPopStates(2) { spy.browserGo(-2) }.map { _ =>
        asked shouldBe List(
          NavigationEvent[AppPage](TextPage("c"), LoginPage, NavigationKind.Back, "/hello/login")
        )
        withClue("the undo must cover the whole distance, forward, in one move: ") {
          spy.moves shouldBe List(2)
        }
        expectCurrent(router, TextPage("c"), "/app/test/c", navigationIndex = 3)
      }
    }
  }
}
