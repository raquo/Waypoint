package com.raquo.waypoint.browser

import com.raquo.laminar.api.L._
import com.raquo.waypoint.{NavigationEvent, Router}
import com.raquo.waypoint.fixtures.{AppPage, HistoryProbe, HistorySpy}
import com.raquo.waypoint.fixtures.AppPage._
import com.raquo.waypoint.navigation.NavigationKind
import org.scalajs.dom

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

  it("on reload, gets the page from the entry's saved state, keeping data that isn't in the URL") {

    val firstPageOwner = newOwner()
    val first = makeRouter(owner = firstPageOwner)
    first.pushState(NotePage(libraryId = 1, noteId = 2, scrollPosition = 500)) // index 1
    firstPageOwner.killSubscriptions()

    val router = reloadRouter()
    expectCurrent(router, NotePage(1, 2, 500), "/app/library/1/note/2", navigationIndex = 1)

    // The saved page is still in the entry, so a later Back to it gets it too.
    router.pushState(LoginPage) // index 2
    HistorySpy.useAsync { spy =>
      HistoryProbe.afterPopStates(1) { spy.browserBack() }.map { _ =>
        expectCurrent(router, NotePage(1, 2, 500), "/app/library/1/note/2", navigationIndex = 1)
        spy.moves shouldBe Nil
      }
    }
  }

  it("on reload, gets the page from the entry's saved state even if the URL has query params that the page doesn't have") {

    val firstPageOwner = newOwner()
    val first = makeRouter(owner = firstPageOwner)
    first.pushState(NotePage(libraryId = 1, noteId = 2, scrollPosition = 500)) // index 1
    // E.g. the server or other code added a query param. We keep the URL as it is.
    dom.window.history.replaceState(dom.window.history.state, "", "/app/library/1/note/2?ref=email")
    firstPageOwner.killSubscriptions()

    val router = reloadRouter()
    expectCurrent(router, NotePage(1, 2, 500), "/app/library/1/note/2?ref=email", navigationIndex = 1)
  }

  it("on reload, gets the page from the entry's saved state even if the browser changed the URL that the app pushed") {

    // The browser saves `?query=it's` as `?query=it%27s`. The router must compare the URLs that
    // its routes make for both pages, not the saved page's URL with the browser's URL.
    val firstPageOwner = newOwner()
    val first = makeRouter(owner = firstPageOwner)
    first.pushState(SearchResultsPage(query = "it's", scrollPosition = 500)) // index 1
    withClue("the browser must change the URL, or this test checks nothing: ") {
      dom.window.location.href shouldBe (origin + "/search/results?query=it%27s")
    }
    firstPageOwner.killSubscriptions()

    val router = reloadRouter()
    expectCurrent(router, SearchResultsPage("it's", 500), "/search/results?query=it%27s", navigationIndex = 1)
  }

  it("on reload, gets the page from the URL if the saved page has a different URL") {

    // E.g. other code changed the entry's URL, but kept our state. The URL wins, because it's
    // what the user sees.
    val firstPageOwner = newOwner()
    val first = makeRouter(owner = firstPageOwner)
    first.pushState(NotePage(libraryId = 1, noteId = 2, scrollPosition = 500)) // index 1
    dom.window.history.replaceState(dom.window.history.state, "", "/app/library/1/note/3")
    firstPageOwner.killSubscriptions()

    val router = reloadRouter()
    expectCurrent(router, NotePage(1, 3, 0), "/app/library/1/note/3", navigationIndex = 1)
  }

  it("on reload, gets the page from the URL if the saved page has no route") {

    val firstPageOwner = newOwner()
    val first = makeRouter(owner = firstPageOwner)
    first.pushState(NotePage(libraryId = 1, noteId = 2, scrollPosition = 500)) // index 1
    // `WorkspacePage` has no route in this router, so it has no URL to compare.
    dom.window.history.replaceState(ourState(1, serializePage(WorkspacePage("w"))), "")
    firstPageOwner.killSubscriptions()

    val router = reloadRouter()
    expectCurrent(router, NotePage(1, 2, 0), "/app/library/1/note/2", navigationIndex = 1)
  }

  it("on reload, calls routeFallback if the URL matches no route, even if the entry has a saved page") {

    // There is no page from the URL to check the saved page against.
    val firstPageOwner = newOwner()
    val first = makeRouter(owner = firstPageOwner)
    first.pushState(NotePage(libraryId = 1, noteId = 2, scrollPosition = 500)) // index 1
    dom.window.history.replaceState(dom.window.history.state, "", "/no-such-route")
    firstPageOwner.killSubscriptions()

    var fallbackUrls = List.empty[String]
    val router = reloadRouter(routeFallback = { url =>
      fallbackUrls = fallbackUrls :+ url
      TextPage("fallback")
    })
    fallbackUrls shouldBe List(origin + "/no-such-route")
    expectCurrent(router, TextPage("fallback"), "/no-such-route", navigationIndex = 1)
  }

  it("on reload, reports a saved page that fails to decode, gets the page from the URL, and saves it") {

    val firstPageOwner = newOwner()
    val first = makeRouter(owner = firstPageOwner)
    first.pushState(NotePage(libraryId = 1, noteId = 2, scrollPosition = 500)) // index 1
    dom.window.history.replaceState(ourState(1, "not a page"), "")
    firstPageOwner.killSubscriptions()

    val router = reloadRouter()
    takeUnhandledErrors().map(_.getMessage) shouldBe List(
      """[Waypoint] Unable to deserialize history state: {"waypoint":{"index":1,"page":"not a page"}}"""
    )
    // The page is saved again, so that this error does not repeat next time.
    expectCurrent(router, NotePage(1, 2, 0), "/app/library/1/note/2", navigationIndex = 1)
  }

  it("on reload, with reconcileInitialPage = Router.useUrlPage, gets the page from the URL, and saves it, as before v10") {

    val firstPageOwner = newOwner()
    val first = makeRouter(owner = firstPageOwner)
    first.pushState(NotePage(libraryId = 1, noteId = 2, scrollPosition = 500)) // index 1
    firstPageOwner.killSubscriptions()

    val router = reloadRouter(reconcileInitialPage = Router.useUrlPage)
    expectCurrent(router, NotePage(1, 2, 0), "/app/library/1/note/2", navigationIndex = 1)

    // The page from the URL replaced the saved page, so a later Back to this entry gets it too.
    router.pushState(LoginPage) // index 2
    HistorySpy.useAsync { spy =>
      HistoryProbe.afterPopStates(1) { spy.browserBack() }.map { _ =>
        expectCurrent(router, NotePage(1, 2, 0), "/app/library/1/note/2", navigationIndex = 1)
        spy.moves shouldBe Nil
      }
    }
  }

  it("on reload, passes the saved page and the page from the URL to reconcileInitialPage, and starts on the page it returns") {

    val firstPageOwner = newOwner()
    val first = makeRouter(owner = firstPageOwner)
    first.pushState(NotePage(libraryId = 1, noteId = 2, scrollPosition = 500)) // index 1
    firstPageOwner.killSubscriptions()

    var calls = List.empty[(AppPage, AppPage)]
    val router = reloadRouter(reconcileInitialPage = { (savedPage, urlPage) =>
      calls = calls :+ ((savedPage, urlPage))
      (savedPage, urlPage) match {
        case (saved: NotePage, fromUrl: NotePage) =>
          // A page that is neither of the two, so we know that the router used it.
          fromUrl.copy(scrollPosition = saved.scrollPosition + 1)
        case _ =>
          urlPage
      }
    })
    calls shouldBe List((NotePage(1, 2, 500), NotePage(1, 2, 0)))
    expectCurrent(router, NotePage(1, 2, 501), "/app/library/1/note/2", navigationIndex = 1)
  }

  it("does not call reconcileInitialPage if there's no saved page with the same URL") {

    var calls = List.empty[(AppPage, AppPage)]
    val recordCall: (AppPage, AppPage) => AppPage = { (savedPage, urlPage) =>
      calls = calls :+ ((savedPage, urlPage))
      savedPage
    }

    // A new entry, with no saved page.
    val firstPageOwner = newOwner()
    val first = makeRouter(owner = firstPageOwner, reconcileInitialPage = recordCall)
    expectCurrent(first, LibraryPage(700), "/app/library/700", navigationIndex = 0)
    calls shouldBe Nil

    // The saved page has a different URL.
    first.pushState(NotePage(libraryId = 1, noteId = 2, scrollPosition = 500)) // index 1
    dom.window.history.replaceState(dom.window.history.state, "", "/app/library/1/note/3")
    firstPageOwner.killSubscriptions()
    val secondPageOwner = newOwner()
    val second = reloadRouter(owner = secondPageOwner, reconcileInitialPage = recordCall)
    expectCurrent(second, NotePage(1, 3, 0), "/app/library/1/note/3", navigationIndex = 1)
    calls shouldBe Nil

    // The saved page fails to decode.
    dom.window.history.replaceState(ourState(1, "not a page"), "")
    secondPageOwner.killSubscriptions()
    val thirdPageOwner = newOwner()
    val third = reloadRouter(owner = thirdPageOwner, reconcileInitialPage = recordCall)
    takeUnhandledErrors().map(_.getMessage) shouldBe List(
      """[Waypoint] Unable to deserialize history state: {"waypoint":{"index":1,"page":"not a page"}}"""
    )
    expectCurrent(third, NotePage(1, 3, 0), "/app/library/1/note/3", navigationIndex = 1)
    calls shouldBe Nil

    // The URL matches no route.
    dom.window.history.replaceState(dom.window.history.state, "", "/no-such-route")
    thirdPageOwner.killSubscriptions()
    val router = reloadRouter(routeFallback = _ => TextPage("fallback"), reconcileInitialPage = recordCall)
    expectCurrent(router, TextPage("fallback"), "/no-such-route", navigationIndex = 1)
    calls shouldBe Nil
  }

  it("on reload, if reconcileInitialPage throws, reports the error, and starts on the page from the URL") {

    val firstPageOwner = newOwner()
    val first = makeRouter(owner = firstPageOwner)
    first.pushState(NotePage(libraryId = 1, noteId = 2, scrollPosition = 500)) // index 1
    firstPageOwner.killSubscriptions()

    val router = reloadRouter(reconcileInitialPage = (_, _) => throw new Exception("Test reconcileInitialPage failed"))
    takeUnhandledErrors().map(_.getMessage) shouldBe List("Test reconcileInitialPage failed")
    expectCurrent(router, NotePage(1, 2, 0), "/app/library/1/note/2", navigationIndex = 1)
  }

  it("on reload, if reconcileInitialPage returns a page with a different URL, reports an error, and starts on the page from the URL") {

    // E.g. the app resets a field that it thought was not in the URL, but it is.
    val firstPageOwner = newOwner()
    val first = makeRouter(owner = firstPageOwner)
    first.pushState(NotePage(libraryId = 1, noteId = 2, scrollPosition = 500)) // index 1
    firstPageOwner.killSubscriptions()

    val router = reloadRouter(reconcileInitialPage = { (savedPage, urlPage) =>
      savedPage match {
        case saved: NotePage =>
          saved.copy(noteId = 0)
        case _ =>
          urlPage
      }
    })
    takeUnhandledErrors().map(_.getMessage) shouldBe List(
      "[Waypoint] reconcileInitialPage must return a page with the URL `/app/library/1/note/2`, but it returned NotePage(1,0,500), with the URL `/app/library/1/note/0`. Using the page from the URL instead."
    )
    expectCurrent(router, NotePage(1, 2, 0), "/app/library/1/note/2", navigationIndex = 1)
  }

  it("on reload, if reconcileInitialPage returns a page with no route, reports an error, and starts on the page from the URL") {

    val firstPageOwner = newOwner()
    val first = makeRouter(owner = firstPageOwner)
    first.pushState(NotePage(libraryId = 1, noteId = 2, scrollPosition = 500)) // index 1
    firstPageOwner.killSubscriptions()

    // `WorkspacePage` has no route in this router.
    val router = reloadRouter(reconcileInitialPage = (_, _) => WorkspacePage("w"))
    takeUnhandledErrors().map(_.getMessage) shouldBe List(
      "[Waypoint] reconcileInitialPage must return a page with the URL `/app/library/1/note/2`, but it returned WorkspacePage(w), which has no route. Using the page from the URL instead."
    )
    expectCurrent(router, NotePage(1, 2, 0), "/app/library/1/note/2", navigationIndex = 1)
  }

  it("on reload, if replaceState throws, reports the error, and keeps the entry's index, so Back still works") {

    val firstPageOwner = newOwner()
    val first = makeRouter(owner = firstPageOwner)
    first.pushState(LoginPage) // index 1
    first.pushState(SignupPage) // index 2
    firstPageOwner.killSubscriptions()

    var asked = List.empty[NavigationEvent[AppPage]]
    val router = withThrowingHistoryMethod("replaceState") {
      reloadRouter(
        preventNavigation = { ev =>
          asked = asked :+ ev
          EventStream.fromValue(false)
        }
      )
    }
    takeUnhandledErrors().map(_.getMessage) shouldBe List("Test replaceState failed")
    withClue("the entry keeps the state saved before the reload: ") {
      expectCurrent(router, SignupPage, "/signup/test", navigationIndex = 2)
    }
    dom.document.title shouldBe "SignupPage"

    HistorySpy.useAsync { spy =>
      HistoryProbe.afterPopStates(1) { spy.browserBack() }.map { _ =>
        asked shouldBe List(
          NavigationEvent[AppPage](SignupPage, LoginPage, NavigationKind.Back, "/hello/login")
        )
        expectCurrent(router, LoginPage, "/hello/login", navigationIndex = 1)
        spy.moves shouldBe Nil
      }
    }
  }
}
