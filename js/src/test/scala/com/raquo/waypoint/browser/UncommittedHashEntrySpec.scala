package com.raquo.waypoint.browser

import com.raquo.laminar.api.L._
import com.raquo.waypoint.NavigationEvent
import com.raquo.waypoint.fixtures.{AppPage, HistoryProbe, HistorySpy}
import com.raquo.waypoint.fixtures.AppPage._
import com.raquo.waypoint.navigation.NavigationKind
import org.scalajs.dom

import scala.scalajs.js

/** Hash change entries whose navigation doesn't commit right away: the guard decides later,
  * prevents it, or a newer navigation supersedes it, or `routeFallback` throws.
  *
  * The browser adds such an entry with null state, and the router works out its index: one more
  * than the entry the browser was on. That works only while the browser comes from that entry.
  * So the router saves the index in the entry as soon as it arrives, and a later visit, from
  * anywhere, reads it like any other entry's index.
  *
  * See [[BrowserNavigationSpec]] for how these tests work.
  */
class UncommittedHashEntrySpec extends BrowserNavigationSpec {

  /** What the router saves in a hash change entry when it arrives: its index, without a page. */
  private def indexOnlyStateJson(index: js.Any): String = js.JSON.stringify(ourState(index, pageStr = null))

  it("saves the index of a hash change entry whose navigation was superseded, so that a later jump onto it gets that index") {

    val guardBus = new EventBus[Boolean]
    var defer = false
    var asked = List.empty[NavigationEvent[AppPage]]
    val router = makeRouter(preventNavigation = { ev =>
      asked = asked :+ ev
      if (defer) guardBus.events else EventStream.fromValue(false)
    })

    router.pushState(LoginPage) // index 1
    router.pushState(SignupPage) // index 2
    asked = Nil
    defer = true

    HistorySpy.useAsync { spy =>
      HistoryProbe
        .afterPopStates(1) { dom.window.location.hash = "#section" } // index 3, pending
        .flatMap { _ =>
          asked shouldBe List(
            NavigationEvent[AppPage](SignupPage, SignupPage, NavigationKind.HashChange, "/signup/test#section")
          )
          withClue("the index is saved as soon as the entry arrives: ") {
            HistoryProbe.stateJson shouldBe indexOnlyStateJson(3)
          }
          router.currentPageSignal.now() shouldBe SignupPage

          // The user presses Back to dismiss the dialog: that's the app's entry, so the hash
          // change is cancelled without asking the guard.
          HistoryProbe.afterPopStates(1) { spy.browserBack() }
        }
        .flatMap { _ =>
          asked.drop(1) shouldBe Nil
          expectCurrent(router, SignupPage, "/signup/test", navigationIndex = 2)
          defer = false
          HistoryProbe.afterPopStates(1) { spy.browserBack() }
        }
        .flatMap { _ =>
          expectCurrent(router, LoginPage, "/hello/login", navigationIndex = 1)
          // Two entries forward at once (e.g. from the Forward button's menu), onto the hash entry.
          HistoryProbe.afterPopStates(1) { spy.browserGo(2) }
        }
        .flatMap { _ =>
          asked.drop(1) shouldBe List(
            NavigationEvent[AppPage](SignupPage, LoginPage, NavigationKind.Back, "/hello/login"),
            NavigationEvent[AppPage](LoginPage, SignupPage, NavigationKind.Forward, "/signup/test#section")
          )
          expectCurrent(router, SignupPage, "/signup/test#section", navigationIndex = 3)
          HistoryProbe.afterPopStates(1) { spy.browserBack() }
        }
        .map { _ =>
          withClue("Back from the hash entry is a navigation to index 2: ") {
            asked.drop(3) shouldBe List(
              NavigationEvent[AppPage](SignupPage, SignupPage, NavigationKind.Back, "/signup/test")
            )
            expectCurrent(router, SignupPage, "/signup/test", navigationIndex = 2)
          }
          spy.moves shouldBe Nil
        }
    }
  }

  it("saves the index of a hash change entry whose navigation was prevented, so that a later jump onto it gets that index") {

    var prevent = false
    var asked = List.empty[NavigationEvent[AppPage]]
    val router = makeRouter(preventNavigation = { ev =>
      asked = asked :+ ev
      EventStream.fromValue(prevent)
    })

    router.pushState(LoginPage) // index 1
    router.pushState(SignupPage) // index 2
    asked = Nil

    HistorySpy.useAsync { spy =>
      prevent = true
      HistoryProbe
        .afterPopStates(2) { dom.window.location.hash = "#section" } // index 3, prevented and undone
        .flatMap { _ =>
          asked shouldBe List(
            NavigationEvent[AppPage](SignupPage, SignupPage, NavigationKind.HashChange, "/signup/test#section")
          )
          spy.moves shouldBe List(-1)
          expectCurrent(router, SignupPage, "/signup/test", navigationIndex = 2)
          prevent = false
          spy.reset()
          HistoryProbe.afterPopStates(1) { spy.browserBack() }
        }
        .flatMap { _ =>
          expectCurrent(router, LoginPage, "/hello/login", navigationIndex = 1)
          HistoryProbe.afterPopStates(1) { spy.browserGo(2) } // onto the hash entry
        }
        .flatMap { _ =>
          asked.drop(1) shouldBe List(
            NavigationEvent[AppPage](SignupPage, LoginPage, NavigationKind.Back, "/hello/login"),
            NavigationEvent[AppPage](LoginPage, SignupPage, NavigationKind.Forward, "/signup/test#section")
          )
          expectCurrent(router, SignupPage, "/signup/test#section", navigationIndex = 3)
          HistoryProbe.afterPopStates(1) { spy.browserBack() }
        }
        .map { _ =>
          asked.drop(3) shouldBe List(
            NavigationEvent[AppPage](SignupPage, SignupPage, NavigationKind.Back, "/signup/test")
          )
          expectCurrent(router, SignupPage, "/signup/test", navigationIndex = 2)
          spy.moves shouldBe Nil
        }
    }
  }

  it("saves the index of a hash change entry that it can't route, so that it knows where the browser is after a later jump onto it") {

    // Other code changed the app's URL (keeping our state, as the README requires) to one that
    // matches no route. The hash change keeps that URL, and the default routeFallback throws.
    val router = makeRouter()
    router.pushState(LoginPage) // index 1
    router.pushState(SignupPage) // index 2
    dom.window.history.replaceState(dom.window.history.state, "", "/nope/not-a-route")

    HistorySpy.useAsync { spy =>
      HistoryProbe
        .afterPopStates(1) { dom.window.location.hash = "#section" } // index 3
        .flatMap { _ =>
          takeUnhandledErrors().map(_.getMessage) shouldBe List(
            s"Test router has no route for URL: $origin/nope/not-a-route#section"
          )
          router.currentPageSignal.now() shouldBe SignupPage
          HistoryProbe.stateJson shouldBe indexOnlyStateJson(3)
          HistoryProbe.afterPopStates(1) { spy.browserGo(-2) }
        }
        .flatMap { _ =>
          expectCurrent(router, LoginPage, "/hello/login", navigationIndex = 1)
          HistoryProbe.afterPopStates(1) { spy.browserGo(2) } // onto the hash entry
        }
        .map { _ =>
          takeUnhandledErrors().map(_.getMessage) shouldBe List(
            s"Test router has no route for URL: $origin/nope/not-a-route#section"
          )
          router.currentPageSignal.now() shouldBe LoginPage
          dom.window.location.href shouldBe (origin + "/nope/not-a-route#section")
          HistoryProbe.stateJson shouldBe indexOnlyStateJson(3)

          router.pushState(TextPage("after"))
          withClue("the push follows the entry the browser is on (index 3): ") {
            expectCurrent(router, TextPage("after"), "/app/test/after", navigationIndex = 4)
          }
          spy.moves shouldBe Nil
        }
    }
  }

  /** The test pushes LoginPage (index 1) and SignupPage (index 2), then makes the guard wait.
    *
    * The app is on index 2. The user goes Back to index 1, and while the guard decides, changes
    * the hash: the browser deletes the app's entry, and the hash entry takes its index, 2. Then
    * the user goes Back to index 1, which supersedes the hash change, and Forward onto the hash
    * entry, before the guard answers.
    *
    * The hash entry has the app's index, but it's not the app's entry, so the router asks the
    * guard about it, and doesn't take it for the app's entry.
    */
  private def onHashEntryWithAppIndex(
    router: com.raquo.waypoint.Router[AppPage],
    spy: HistorySpy,
    asked: () => List[NavigationEvent[AppPage]]
  ): scala.concurrent.Future[Unit] = {
    HistoryProbe
      .afterPopStates(1) { spy.browserBack() } // index 1, pending
      .flatMap(_ => HistoryProbe.afterPopStates(1) { dom.window.location.hash = "#section" }) // index 2, pending
      .flatMap { _ =>
        HistoryProbe.stateJson shouldBe indexOnlyStateJson(2)
        HistoryProbe.afterPopStates(1) { spy.browserBack() } // index 1, pending
      }
      .flatMap(_ => HistoryProbe.afterPopStates(1) { spy.browserForward() }) // the hash entry
      .map { _ =>
        asked().drop(2) shouldBe List(
          NavigationEvent[AppPage](SignupPage, LoginPage, NavigationKind.Back, "/hello/login"),
          NavigationEvent[AppPage](SignupPage, LoginPage, NavigationKind.HashChange, "/hello/login#section"),
          NavigationEvent[AppPage](SignupPage, LoginPage, NavigationKind.Back, "/hello/login"),
          NavigationEvent[AppPage](SignupPage, LoginPage, NavigationKind.Forward, "/hello/login#section")
        )
        router.currentPageSignal.now() shouldBe SignupPage
        dom.window.location.href shouldBe (origin + "/hello/login#section")
        spy.moves shouldBe Nil
        ()
      }
  }

  it("asks the guard about a move onto a hash entry that took the app's index after the browser deleted the app's entry, and commits it if allowed") {
    val guardBus = new EventBus[Boolean]
    var defer = false
    var asked = List.empty[NavigationEvent[AppPage]]
    val router = makeRouter(preventNavigation = { ev =>
      asked = asked :+ ev
      if (defer) guardBus.events else EventStream.fromValue(false)
    })

    router.pushState(LoginPage) // index 1
    router.pushState(SignupPage) // index 2

    HistorySpy.useAsync { spy =>
      defer = true
      onHashEntryWithAppIndex(router, spy, () => asked)
        .flatMap { _ =>
          guardBus.emit(false)
          expectCurrent(router, LoginPage, "/hello/login#section", navigationIndex = 2)
          defer = false
          HistoryProbe.afterPopStates(1) { spy.browserBack() }
        }
        .map { _ =>
          asked.drop(6) shouldBe List(
            NavigationEvent[AppPage](LoginPage, LoginPage, NavigationKind.Back, "/hello/login")
          )
          expectCurrent(router, LoginPage, "/hello/login", navigationIndex = 1)
          spy.moves shouldBe Nil
        }
    }
  }

  it("asks the guard about a move onto a hash entry that took the app's index after the browser deleted the app's entry, and writes the app's entry there if prevented") {
    val guardBus = new EventBus[Boolean]
    var defer = false
    var asked = List.empty[NavigationEvent[AppPage]]
    val router = makeRouter(preventNavigation = { ev =>
      asked = asked :+ ev
      if (defer) guardBus.events else EventStream.fromValue(false)
    })

    router.pushState(LoginPage) // index 1
    router.pushState(SignupPage) // index 2

    HistorySpy.useAsync { spy =>
      defer = true
      onHashEntryWithAppIndex(router, spy, () => asked)
        .flatMap { _ =>
          guardBus.emit(true)
          withClue("the app's entry is gone, so its page and URL are written into the hash entry: ") {
            expectCurrent(router, SignupPage, "/signup/test", navigationIndex = 2)
          }
          spy.moves shouldBe Nil
          defer = false
          HistoryProbe.afterPopStates(1) { spy.browserBack() }
        }
        .map { _ =>
          asked.drop(6) shouldBe List(
            NavigationEvent[AppPage](SignupPage, LoginPage, NavigationKind.Back, "/hello/login")
          )
          expectCurrent(router, LoginPage, "/hello/login", navigationIndex = 1)
          spy.moves shouldBe Nil
        }
    }
  }

  it("on reload on a hash change entry whose navigation was pending, keeps the index saved in it") {

    val firstPageOwner = newOwner()
    val guardBus = new EventBus[Boolean]
    var defer = false
    val first = makeRouter(
      owner = firstPageOwner,
      preventNavigation = _ => if (defer) guardBus.events else EventStream.fromValue(false)
    )
    first.pushState(LoginPage) // index 1
    first.pushState(SignupPage) // index 2
    defer = true

    var asked = List.empty[NavigationEvent[AppPage]]

    HistorySpy.useAsync { spy =>
      HistoryProbe
        .afterPopStates(1) { dom.window.location.hash = "#section" } // index 3, pending
        .flatMap { _ =>
          firstPageOwner.killSubscriptions()
          val router = reloadRouter(preventNavigation = { ev =>
            asked = asked :+ ev
            EventStream.fromValue(false)
          })
          expectCurrent(router, SignupPage, "/signup/test#section", navigationIndex = 3)
          HistoryProbe.afterPopStates(1) { spy.browserBack() }.map { _ =>
            asked shouldBe List(
              NavigationEvent[AppPage](SignupPage, SignupPage, NavigationKind.Back, "/signup/test")
            )
            expectCurrent(router, SignupPage, "/signup/test", navigationIndex = 2)
            spy.moves shouldBe Nil
          }
        }
    }
  }

  it("if replaceState throws for a hash change that the guard allows right away, reports both failed writes, and commits it") {

    // The guard answers after the popstate handler returns, so the router saves the entry's index
    // first, and the commit writes the entry again. Both writes fail here.
    val router = makeRouter()
    router.pushState(LoginPage) // index 1

    HistorySpy.useAsync { spy =>
      withThrowingHistoryMethodAsync("replaceState") {
        HistoryProbe.afterPopStates(1) { dom.window.location.hash = "#section" } // index 2
      }.map { _ =>
        takeUnhandledErrors().map(_.getMessage) shouldBe List("Test replaceState failed", "Test replaceState failed")
        withClue("the browser is already on the entry, so the router follows it: ") {
          router.currentPageSignal.now() shouldBe LoginPage
        }
        dom.window.location.href shouldBe (origin + "/hello/login#section")
        HistoryProbe.stateJson shouldBe "null"

        withClue("the router still knows the browser is on index 2: ") {
          router.pushState(SignupPage)
          expectCurrent(router, SignupPage, "/signup/test", navigationIndex = 3)
        }
        spy.moves shouldBe Nil
      }
    }
  }

  it("if saving the index of a new hash change entry throws, reports the error, and a push over it saves the index") {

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
    asked = Nil
    defer = true

    HistorySpy.useAsync { spy =>
      withThrowingHistoryMethodAsync("replaceState") {
        HistoryProbe.afterPopStates(1) { dom.window.location.hash = "#section" } // index 3, pending
      }.flatMap { _ =>
        takeUnhandledErrors().map(_.getMessage) shouldBe List("Test replaceState failed")
        HistoryProbe.stateJson shouldBe "null"

        // The push supersedes the hash change, and saves the hash entry's index before it pushes.
        defer = false
        router.pushState(TextPage("four"))
        expectCurrent(router, TextPage("four"), "/app/test/four", navigationIndex = 4)

        prevent = true
        HistoryProbe.afterPopStates(2) { spy.browserBack() }
      }.map { _ =>
        asked shouldBe List(
          NavigationEvent[AppPage](SignupPage, SignupPage, NavigationKind.HashChange, "/signup/test#section"),
          NavigationEvent[AppPage](SignupPage, TextPage("four"), NavigationKind.Push, "/app/test/four"),
          NavigationEvent[AppPage](TextPage("four"), SignupPage, NavigationKind.Back, "/signup/test#section")
        )
        withClue("Back to the hash entry is a Back to index 3, so the undo is +1: ") {
          spy.moves shouldBe List(1)
        }
        expectCurrent(router, TextPage("four"), "/app/test/four", navigationIndex = 4)
      }
    }
  }
}
