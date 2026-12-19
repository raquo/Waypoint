package com.raquo.waypoint.browser

import com.raquo.laminar.api.L._
import com.raquo.waypoint.{NavigationEvent, Router}
import com.raquo.waypoint.fixtures.{AppPage, HistoryProbe, HistorySpy}
import com.raquo.waypoint.fixtures.AppPage._
import com.raquo.waypoint.navigation.NavigationKind
import org.scalajs.dom
import org.scalatest.Assertion

import scala.concurrent.Future
import scala.scalajs.js

/** Entries without valid state of ours: hash change entries that the browser creates, pages
  * saved by older versions of Waypoint, and entries whose state we can't decode.
  *
  * Some tests put other code's state in an entry, to check that the router doesn't break on it.
  * Waypoint doesn't support other code adding entries or replacing our state, so these tests
  * don't check that the guard works there.
  *
  * See [[BrowserNavigationSpec]] for how these tests work.
  */
class ForeignEntrySpec extends BrowserNavigationSpec {

  it("prevents a real hash change, undoes it by going back, and allows a later hash change") {

    var prevent = false
    var asked = List.empty[NavigationEvent[AppPage]]
    val router = makeRouter(preventNavigation = { ev =>
      asked = asked :+ ev
      EventStream.fromValue(prevent)
    })

    expectCurrent(router, LibraryPage(700), "/app/library/700", navigationIndex = 0)

    HistorySpy.useAsync { spy =>
      prevent = true

      // A hash change is not a navigation the router made: the browser appends a history entry
      // with a null state and fires a popstate for it, which is how the router recognizes it.
      // Undoing it means going back, and that produces the second popstate we wait for.
      HistoryProbe
        .afterPopStates(2) { dom.window.location.hash = "#section" }
        .map { _ =>
          asked shouldBe List(
            NavigationEvent[AppPage](LibraryPage(700), LibraryPage(700), NavigationKind.HashChange, "/app/library/700#section")
          )
          withClue("a prevented hash change must be undone by going one entry back: ") {
            spy.moves shouldBe List(-1)
          }
          expectCurrent(router, LibraryPage(700), "/app/library/700", navigationIndex = 0)
        }
        .flatMap { _ =>
          prevent = false
          spy.reset()
          HistoryProbe.afterPopStates(1) { dom.window.location.hash = "#section" }.map { _ =>
            asked.drop(1) shouldBe List(
              NavigationEvent[AppPage](LibraryPage(700), LibraryPage(700), NavigationKind.HashChange, "/app/library/700#section")
            )
            // An allowed hash change is committed by re-stamping the entry the browser created,
            // so that a later Back / Forward to it can be recognized like any other.
            expectCurrent(router, LibraryPage(700), "/app/library/700#section", navigationIndex = 1)
            withClue("an allowed navigation must not be undone: ") {
              spy.moves shouldBe Nil
            }
          }
        }
    }
  }

  it("recovers from an undecodable history state by routing from the URL, reports it, and re-stamps the entry") {

    // A same-document history entry holds non-null state the codec can't decode (here a string
    // that `deserializePage` can't decode). On popState onto it, the URL is authoritative, so the
    // router recovers the page from the URL rather than throwing, reports the decode failure via
    // Airstream unhandled errors, and saves the page again so a later back / forward decodes it.
    // An entry with undecodable state at a URL that matches a route, with the app's own entry
    // pushed on top of it (makeRouter pushes `/app/library/700`), leaving it one Back away.
    dom.window.history.pushState("undecodable-state-without-index", "", "/hello/login")

    val router = makeRouter(preventNavigation = _ => EventStream.fromValue(false)) // allow everything
    expectCurrent(router, LibraryPage(700), "/app/library/700", navigationIndex = 0)

    HistorySpy.useAsync { spy =>
      HistoryProbe
        .afterPopStates(1) { spy.browserBack() }
        .map { _ =>
          // Landed on the undecodable entry: the page is recovered from the URL, not the state,
          // and expectCurrent also confirms the entry was saved again with LoginPage. The entry
          // had no index of ours, so it still has none.
          expectCurrent(router, LoginPage, "/hello/login", navigationIndex = null)

          withClue("the decode failure must be reported exactly once, and not swallowed: ") {
            takeUnhandledErrors().map(_.getMessage) shouldBe List(
              "[Waypoint] Unable to deserialize history state: \"undecodable-state-without-index\""
            )
          }

          withClue("an allowed recovery must not move the browser: ") {
            spy.moves shouldBe Nil
          }

          // Not wedged: an ordinary navigation still works. The router doesn't know the
          // index of this entry, so it starts counting from 0 again.
          router.pushState(SignupPage)
          expectCurrent(router, SignupPage, "/signup/test", navigationIndex = 0)
        }
    }
  }

  it("treats going to an entry whose page no longer decodes as a Back, and saves the page again") {

    // E.g. a new version of the app changed how pages are serialized. The old entries still have
    // our index, so going to them is still a normal Back, but we get the page from the URL.
    var prevent = false
    var asked = List.empty[NavigationEvent[AppPage]]
    val router = makeRouter(preventNavigation = { ev =>
      asked = asked :+ ev
      EventStream.fromValue(prevent)
    })

    router.pushState(LoginPage) // index 1
    router.pushState(SignupPage) // index 2

    HistorySpy.useAsync { spy =>
      HistoryProbe
        .afterPopStates(1) { spy.browserBack() }
        .flatMap { _ =>
          // Corrupt the page of the index 1 entry, keeping its index.
          dom.window.history.replaceState(ourState(1, "{not a page"), "", "/hello/login")
          HistoryProbe.afterPopStates(1) { spy.browserForward() }
        }
        .flatMap { _ =>
          expectCurrent(router, SignupPage, "/signup/test", navigationIndex = 2)
          asked shouldBe List(
            NavigationEvent[AppPage](LibraryPage(700), LoginPage, NavigationKind.Push, "/hello/login"),
            NavigationEvent[AppPage](LoginPage, SignupPage, NavigationKind.Push, "/signup/test"),
            NavigationEvent[AppPage](SignupPage, LoginPage, NavigationKind.Back, "/hello/login"),
            NavigationEvent[AppPage](LoginPage, SignupPage, NavigationKind.Forward, "/signup/test")
          )
          asked = Nil
          prevent = true
          HistoryProbe.afterPopStates(2) { spy.browserBack() }.map { _ =>
            asked shouldBe List(
              NavigationEvent[AppPage](SignupPage, LoginPage, NavigationKind.Back, "/hello/login")
            )
            withClue("a prevented Back must be undone by going one entry forward: ") {
              spy.moves shouldBe List(1)
            }
            expectCurrent(router, SignupPage, "/signup/test", navigationIndex = 2)
            takeUnhandledErrors().map(_.getMessage) shouldBe List("""[Waypoint] Unable to deserialize history state: {"waypoint":{"index":1,"page":"{not a page"}}""")
          }
        }
        .flatMap { _ =>
          prevent = false
          spy.reset()
          HistoryProbe.afterPopStates(1) { spy.browserBack() }.map { _ =>
            asked shouldBe List(
              NavigationEvent[AppPage](SignupPage, LoginPage, NavigationKind.Back, "/hello/login"),
              NavigationEvent[AppPage](SignupPage, LoginPage, NavigationKind.Back, "/hello/login")
            )
            // expectCurrent also checks that the page was saved into the entry again.
            expectCurrent(router, LoginPage, "/hello/login", navigationIndex = 1)
            takeUnhandledErrors().map(_.getMessage) shouldBe List("""[Waypoint] Unable to deserialize history state: {"waypoint":{"index":1,"page":"{not a page"}}""")
            spy.moves shouldBe Nil
          }
        }
        .flatMap { _ =>
          // The page was saved again, so going to this entry again causes no error.
          HistoryProbe.afterPopStates(1) { spy.browserForward() }
            .flatMap(_ => HistoryProbe.afterPopStates(1) { spy.browserBack() })
            .map { _ =>
              asked.drop(2) shouldBe List(
                NavigationEvent[AppPage](LoginPage, SignupPage, NavigationKind.Forward, "/signup/test"),
                NavigationEvent[AppPage](SignupPage, LoginPage, NavigationKind.Back, "/hello/login")
              )
              expectCurrent(router, LoginPage, "/hello/login", navigationIndex = 1)
            }
        }
    }
  }

  it("saves the page into the entry in the current format on Back, keeping data that isn't in the URL") {

    // E.g. an older version of the app saved the page in a format that the codec can still read.
    // Going Back to that entry saves the page in the current format. Here the "old format" is the
    // same JSON with extra spaces.
    var asked = List.empty[NavigationEvent[AppPage]]
    val router = makeRouter(preventNavigation = { ev =>
      asked = asked :+ ev
      EventStream.fromValue(false) // allow everything
    })

    // `scrollPosition` is not in the URL, only in the history state.
    val notePage = NotePage(libraryId = 1, noteId = 2, scrollPosition = 5)
    router.pushState(notePage) // index 1
    val oldFormat = ourState(1, serializePage(notePage).replace(",", " , "))
    dom.window.history.replaceState(oldFormat, "", "/app/library/1/note/2")
    router.pushState(SignupPage) // index 2

    HistorySpy.useAsync { spy =>
      HistoryProbe.afterPopStates(1) { spy.browserBack() }.map { _ =>
        asked shouldBe List(
          NavigationEvent[AppPage](LibraryPage(700), notePage, NavigationKind.Push, "/app/library/1/note/2"),
          NavigationEvent[AppPage](notePage, SignupPage, NavigationKind.Push, "/signup/test"),
          NavigationEvent[AppPage](SignupPage, notePage, NavigationKind.Back, "/app/library/1/note/2")
        )
        // expectCurrent checks that the entry now has the page in the current format.
        expectCurrent(router, notePage, "/app/library/1/note/2", navigationIndex = 1)
        spy.moves shouldBe Nil
      }
    }
  }

  it("gets the page from an entry saved by Waypoint v9, without an error, keeping data that isn't in the URL") {

    // Waypoint v9 saved just the serialized page, without our index. E.g. the user had the old
    // version of the app open, then reloaded the page after a deploy, then went Back.
    var asked = List.empty[NavigationEvent[AppPage]]
    val router = makeRouter(preventNavigation = { ev =>
      asked = asked :+ ev
      EventStream.fromValue(false) // allow everything
    })

    // `scrollPosition` is not in the URL, only in the history state.
    val notePage = NotePage(libraryId = 1, noteId = 2, scrollPosition = 5)
    router.pushState(notePage) // index 1
    dom.window.history.replaceState(serializePage(notePage), "", "/app/library/1/note/2") // v9 format
    router.pushState(SignupPage) // index 2

    HistorySpy.useAsync { spy =>
      HistoryProbe.afterPopStates(1) { spy.browserBack() }.map { _ =>
        withClue("without our index, we can't tell this is a Back, so we don't ask the guard: ") {
          asked shouldBe List(
            NavigationEvent[AppPage](LibraryPage(700), notePage, NavigationKind.Push, "/app/library/1/note/2"),
            NavigationEvent[AppPage](notePage, SignupPage, NavigationKind.Push, "/signup/test")
          )
        }
        // The page comes from the state, with its `scrollPosition`. The entry now has the page
        // in the current format, and still no index.
        expectCurrent(router, notePage, "/app/library/1/note/2", navigationIndex = null)
        spy.moves shouldBe Nil
      }
    }
  }

  it("on Back, reads our index and page even if other code added fields to the state, and then saves only ours") {

    // E.g. another library called `history.replaceState({...history.state, foo: 1})`. Waypoint
    // owns `history.state`, so it doesn't keep such fields when it saves the entry again.
    var asked = List.empty[NavigationEvent[AppPage]]
    val router = makeRouter(preventNavigation = { ev =>
      asked = asked :+ ev
      EventStream.fromValue(false) // allow everything
    })

    // `scrollPosition` is not in the URL, only in the history state.
    val notePage = NotePage(libraryId = 1, noteId = 2, scrollPosition = 5)
    router.pushState(notePage) // index 1
    dom.window.history.replaceState(
      js.Dynamic.literal(foo = 1, waypoint = js.Dynamic.literal(index = 1, page = serializePage(notePage))),
      "",
      "/app/library/1/note/2"
    )
    router.pushState(SignupPage) // index 2

    HistorySpy.useAsync { spy =>
      HistoryProbe.afterPopStates(1) { spy.browserBack() }.map { _ =>
        asked shouldBe List(
          NavigationEvent[AppPage](LibraryPage(700), notePage, NavigationKind.Push, "/app/library/1/note/2"),
          NavigationEvent[AppPage](notePage, SignupPage, NavigationKind.Push, "/signup/test"),
          NavigationEvent[AppPage](SignupPage, notePage, NavigationKind.Back, "/app/library/1/note/2")
        )
        withClue("the page comes from the state, and the entry now has only our field: ") {
          expectCurrent(router, notePage, "/app/library/1/note/2", navigationIndex = 1)
        }
        spy.moves shouldBe Nil
      }
    }
  }

  it("on Back to an entry whose saved page is not a string, keeps its index, reports it, and gets the page from the URL") {

    var asked = List.empty[NavigationEvent[AppPage]]
    val router = makeRouter(preventNavigation = { ev =>
      asked = asked :+ ev
      EventStream.fromValue(false) // allow everything
    })

    router.pushState(NotePage(libraryId = 1, noteId = 2, scrollPosition = 5)) // index 1
    dom.window.history.replaceState(
      js.Dynamic.literal(waypoint = js.Dynamic.literal(index = 1, page = 42)),
      "",
      "/app/library/1/note/2"
    )
    router.pushState(SignupPage) // index 2

    HistorySpy.useAsync { spy =>
      HistoryProbe.afterPopStates(1) { spy.browserBack() }.map { _ =>
        withClue("the entry still has our index, so this is a Back: ") {
          asked.drop(2) shouldBe List(
            NavigationEvent[AppPage](SignupPage, NotePage(1, 2, 0), NavigationKind.Back, "/app/library/1/note/2")
          )
        }
        takeUnhandledErrors().map(_.getMessage) shouldBe List(
          """[Waypoint] Unable to deserialize history state: {"waypoint":{"index":1,"page":42}}"""
        )
        // The page comes from the URL, so `scrollPosition` is lost. It's saved into the entry again.
        expectCurrent(router, NotePage(1, 2, 0), "/app/library/1/note/2", navigationIndex = 1)
        spy.moves shouldBe Nil
      }
    }
  }

  it("keeps track of where the browser is when it can't route the entry the browser moved to") {

    // If we can't get a page for the entry (`routeFallback` throws), the app stays on its page,
    // but the router must still know where the browser is, so that the next push gets the
    // right index.
    val router = makeRouter() // the default routeFallback throws
    router.pushState(LoginPage) // index 1
    router.pushState(SignupPage) // index 2

    HistorySpy.useAsync { spy =>
      HistoryProbe
        .afterPopStates(1) { spy.browserBack() }
        .flatMap { _ =>
          // Make the page in the index 1 entry undecodable, and its URL unroutable.
          dom.window.history.replaceState(ourState(1, "{not a page"), "", "/nope/not-a-route")
          HistoryProbe.afterPopStates(1) { spy.browserBack() }
        }
        .flatMap { _ =>
          expectCurrent(router, LibraryPage(700), "/app/library/700", navigationIndex = 0)
          takeUnhandledErrors() shouldBe Nil
          HistoryProbe.afterPopStates(1) { spy.browserForward() }
        }
        .map { _ =>
          withClue("both failures must be reported (undecodable page, no route): ") {
            takeUnhandledErrors().map(_.getMessage) shouldBe List(
              """[Waypoint] Unable to deserialize history state: {"waypoint":{"index":1,"page":"{not a page"}}""",
              s"Test router has no route for URL: $origin/nope/not-a-route"
            )
          }
          // The app could not follow, so it stays where it was.
          router.currentPageSignal.now() shouldBe LibraryPage(700)
          dom.window.location.href shouldBe (origin + "/nope/not-a-route")

          router.pushState(TextPage("after"))
          withClue("the push follows the entry the browser is on (index 1): ") {
            expectCurrent(router, TextPage("after"), "/app/test/after", navigationIndex = 2)
          }
          spy.moves shouldBe Nil
        }
    }
  }

  /** Sets up this history, with the app on SignupPage:
    *  - index 1: LoginPage
    *  - index 2: an entry with an undecodable page, at a URL that matches no route
    *  - index 3: SignupPage, the app's entry
    *
    * E.g. the app was updated, and the page class and its route were removed. The test's guard
    * must allow everything while this runs.
    */
  private def withEntryWithoutPage(router: Router[AppPage], spy: HistorySpy): Future[Unit] = {
    router.pushState(LoginPage) // index 1
    router.pushState(TextPage("removed")) // index 2
    router.pushState(SignupPage) // index 3
    HistoryProbe
      .afterPopStates(1) { spy.browserBack() }
      .flatMap { _ =>
        dom.window.history.replaceState(ourState(2, "{not a page"), "", "/nope/not-a-route")
        HistoryProbe.afterPopStates(1) { spy.browserForward() }
      }
      .map { _ =>
        expectCurrent(router, SignupPage, "/signup/test", navigationIndex = 3)
        takeUnhandledErrors() shouldBe Nil
        spy.reset()
      }
  }

  private def expectNoPageErrors()(implicit pos: org.scalactic.source.Position): Assertion = {
    withClue("both failures must be reported (undecodable page, no route): ") {
      takeUnhandledErrors().map(_.getMessage) shouldBe List(
        """[Waypoint] Unable to deserialize history state: {"waypoint":{"index":2,"page":"{not a page"}}""",
        s"Test router has no route for URL: $origin/nope/not-a-route"
      )
    }
  }

  it("lets the user go Back past an entry it can't route, and can prevent that Back") {

    // We don't undo a move to an entry we have no page for (see README, "Failing to Match
    // Routes"): with a `routeFallback` that throws, the user could then never go Back past it.
    var prevent = false
    var asked = List.empty[NavigationEvent[AppPage]]
    val router = makeRouter(preventNavigation = { ev =>
      asked = asked :+ ev
      EventStream.fromValue(prevent)
    }) // the default routeFallback throws

    HistorySpy.useAsync { spy =>
      withEntryWithoutPage(router, spy)
        .flatMap { _ =>
          asked = Nil
          HistoryProbe.afterPopStates(1) { spy.browserBack() }.map { _ =>
            expectNoPageErrors()
            withClue("the app stays on its page, but the browser stays on the entry: ") {
              router.currentPageSignal.now() shouldBe SignupPage
              dom.window.location.href shouldBe (origin + "/nope/not-a-route")
            }
            withClue("there's no page to ask the guard about: ") {
              asked shouldBe Nil
            }
            spy.moves shouldBe Nil
          }
        }
        .flatMap { _ =>
          // Back again is a move from the app's page, two entries back. If the guard prevents
          // it, the undo takes the browser back to the app's entry, past the one without a page.
          prevent = true
          HistoryProbe.afterPopStates(2) { spy.browserBack() }.map { _ =>
            asked shouldBe List(
              NavigationEvent[AppPage](SignupPage, LoginPage, NavigationKind.Back, "/hello/login")
            )
            spy.moves shouldBe List(2)
            expectCurrent(router, SignupPage, "/signup/test", navigationIndex = 3)
            takeUnhandledErrors() shouldBe Nil
          }
        }
        .flatMap { _ =>
          prevent = false
          spy.reset()
          HistoryProbe.afterPopStates(1) { spy.browserBack() }.map { _ =>
            expectNoPageErrors()
            router.currentPageSignal.now() shouldBe SignupPage
          }
        }
        .flatMap { _ =>
          HistoryProbe.afterPopStates(1) { spy.browserBack() }.map { _ =>
            asked.drop(1) shouldBe List(
              NavigationEvent[AppPage](SignupPage, LoginPage, NavigationKind.Back, "/hello/login")
            )
            expectCurrent(router, LoginPage, "/hello/login", navigationIndex = 1)
            spy.moves shouldBe Nil
          }
        }
    }
  }

  it("is back in sync when the user goes Forward from an entry it can't route to the app's entry") {

    var prevent = false
    var asked = List.empty[NavigationEvent[AppPage]]
    val router = makeRouter(preventNavigation = { ev =>
      asked = asked :+ ev
      EventStream.fromValue(prevent)
    }) // the default routeFallback throws

    HistorySpy.useAsync { spy =>
      withEntryWithoutPage(router, spy)
        .flatMap { _ =>
          HistoryProbe.afterPopStates(1) { spy.browserBack() }.map { _ =>
            expectNoPageErrors()
          }
        }
        .flatMap { _ =>
          asked = Nil
          HistoryProbe.afterPopStates(1) { spy.browserForward() }.map { _ =>
            withClue("landing on the app's entry is not a navigation: ") {
              asked shouldBe Nil
            }
            expectCurrent(router, SignupPage, "/signup/test", navigationIndex = 3)
            takeUnhandledErrors() shouldBe Nil

            // The router knows the browser is on the app's entry again, so a prevented push
            // has nothing to undo.
            prevent = true
            router.pushState(TextPage("prevented"))
            asked shouldBe List(
              NavigationEvent[AppPage](SignupPage, TextPage("prevented"), NavigationKind.Push, "/app/test/prevented")
            )
            spy.moves shouldBe Nil
            expectCurrent(router, SignupPage, "/signup/test", navigationIndex = 3)
          }
        }
    }
  }

  it("shows the routeFallback page when the user goes Back to an entry it can't route") {

    // What the README recommends: a `routeFallback` that returns a "not found" page instead of
    // throwing. Then the app and the URL always match.
    var asked = List.empty[NavigationEvent[AppPage]]
    val router = makeRouter(
      preventNavigation = { ev =>
        asked = asked :+ ev
        EventStream.fromValue(false)
      },
      routeFallback = _ => TextPage("not found")
    )

    HistorySpy.useAsync { spy =>
      withEntryWithoutPage(router, spy)
        .flatMap { _ =>
          asked = Nil
          HistoryProbe.afterPopStates(1) { spy.browserBack() }.map { _ =>
            withClue("only the decode error, the URL is handled by routeFallback: ") {
              takeUnhandledErrors().map(_.getMessage) shouldBe List(
                """[Waypoint] Unable to deserialize history state: {"waypoint":{"index":2,"page":"{not a page"}}"""
              )
            }
            asked shouldBe List(
              NavigationEvent[AppPage](SignupPage, TextPage("not found"), NavigationKind.Back, "/nope/not-a-route")
            )
            // The fallback page is saved in the entry, replacing the page that failed to decode.
            expectCurrent(router, TextPage("not found"), "/nope/not-a-route", navigationIndex = 2)
          }
        }
        .flatMap { _ =>
          HistoryProbe.afterPopStates(1) { spy.browserForward() }.map { _ =>
            expectCurrent(router, SignupPage, "/signup/test", navigationIndex = 3)
          }
        }
        .flatMap { _ =>
          HistoryProbe.afterPopStates(1) { spy.browserBack() }.map { _ =>
            withClue("the saved fallback page decodes, so there are no errors this time: ") {
              takeUnhandledErrors() shouldBe Nil
            }
            expectCurrent(router, TextPage("not found"), "/nope/not-a-route", navigationIndex = 2)
            spy.moves shouldBe Nil
          }
        }
    }
  }

  it("completes a hash change to a page whose title fails, reports the error, and keeps the current title") {

    val router = makeRouter(getPageTitle = { page =>
      if (page == LibraryPage(700) && dom.window.location.hash.nonEmpty) {
        throw new Exception("Test title failed for LibraryPage(700) with a hash")
      } else {
        page.toString
      }
    })
    dom.document.title shouldBe "LibraryPage(700)"

    HistorySpy.useAsync { spy =>
      HistoryProbe
        .afterPopStates(1) { dom.window.location.hash = "#section" }
        .map { _ =>
          expectCurrent(router, LibraryPage(700), "/app/library/700#section", navigationIndex = 1)
          dom.document.title shouldBe "LibraryPage(700)"
          takeUnhandledErrors().map(_.getMessage) shouldBe List("Test title failed for LibraryPage(700) with a hash")
          spy.moves shouldBe Nil
        }
    }
  }

  it("cancels a pending navigation when the browser moves to an entry it can't route") {

    // The user went somewhere while the guard was deciding, so the pending navigation must not
    // commit, even though the app can't follow the user there.
    val guardBus = new EventBus[Boolean]
    var deferGuard = false
    var asked = List.empty[NavigationEvent[AppPage]]
    val router = makeRouter(preventNavigation = { ev =>
      asked = asked :+ ev
      if (deferGuard) guardBus.events else EventStream.fromValue(false)
    }) // the default routeFallback throws

    HistorySpy.useAsync { spy =>
      withEntryWithoutPage(router, spy)
        .flatMap { _ =>
          deferGuard = true
          asked = Nil
          router.pushState(TextPage("pending"))
          asked shouldBe List(
            NavigationEvent[AppPage](SignupPage, TextPage("pending"), NavigationKind.Push, "/app/test/pending")
          )
          HistoryProbe.afterPopStates(1) { spy.browserBack() }
        }
        .map { _ =>
          expectNoPageErrors()
          withClue("the guard must not be asked about an entry the app can't route: ") {
            asked shouldBe List(
              NavigationEvent[AppPage](SignupPage, TextPage("pending"), NavigationKind.Push, "/app/test/pending")
            )
          }

          // The pending push's late answer must be ignored.
          guardBus.emit(false)
          router.currentPageSignal.now() shouldBe SignupPage
          dom.window.location.href shouldBe (origin + "/nope/not-a-route")
          spy.moves shouldBe Nil

          deferGuard = false
          router.pushState(TextPage("after"))
          withClue("the push follows the entry the browser is on (index 2): ") {
            expectCurrent(router, TextPage("after"), "/app/test/after", navigationIndex = 3)
          }
          spy.moves shouldBe Nil
        }
    }
  }

  it("saves the index into the initial entry even if routeFallback throws, so going Back to it is a Back") {

    // The initial URL matches no route, and `routeFallback` throws. If we did not save our index
    // in that entry, going Back to it would look like a new entry one step forward, and the next
    // push would get the wrong index.
    val router = makeRouter(initialRelativeUrl = "/nope/not-a-route") // the default routeFallback throws
    HistoryProbe.stateJson shouldBe js.JSON.stringify(ourState(0, pageStr = null))

    router.pushState(LoginPage) // index 1
    expectCurrent(router, LoginPage, "/hello/login", navigationIndex = 1)

    HistorySpy.useAsync { spy =>
      HistoryProbe
        .afterPopStates(1) { spy.browserBack() }
        .map { _ =>
          withClue("no route for the entry, and routeFallback threw: ") {
            takeUnhandledErrors().map(_.getMessage) shouldBe List(
              s"Test router has no route for URL: $origin/nope/not-a-route"
            )
          }
          // The app could not follow, so it stays where it was.
          router.currentPageSignal.now() shouldBe LoginPage
          dom.window.location.href shouldBe (origin + "/nope/not-a-route")

          router.pushState(SignupPage)
          withClue("the push follows the entry the browser is on (index 0): ") {
            expectCurrent(router, SignupPage, "/signup/test", navigationIndex = 1)
          }
          spy.moves shouldBe Nil
        }
    }
  }

  it("saves the fallback page into its history entry, so going Back to it is a Back") {

    // If we did not save our state in the fallback page's entry, going Back to it would look
    // like a new hash change entry, i.e. a step forward.
    var prevent = false
    var asked = List.empty[NavigationEvent[AppPage]]
    val router = makeRouter(
      preventNavigation = { ev =>
        asked = asked :+ ev
        EventStream.fromValue(prevent)
      },
      routeFallback = _ => HomePage,
      initialRelativeUrl = "/nope/not-a-route"
    )

    expectCurrent(router, HomePage, "/nope/not-a-route", navigationIndex = 0)

    router.pushState(LoginPage) // index 1

    HistorySpy.useAsync { spy =>
      prevent = true
      HistoryProbe
        .afterPopStates(2) { spy.browserBack() }
        .map { _ =>
          asked shouldBe List(
            NavigationEvent[AppPage](HomePage, LoginPage, NavigationKind.Push, "/hello/login"),
            NavigationEvent[AppPage](LoginPage, HomePage, NavigationKind.Back, "/nope/not-a-route")
          )
          withClue("a prevented Back must be undone by going one entry forward: ") {
            spy.moves shouldBe List(1)
          }
          expectCurrent(router, LoginPage, "/hello/login", navigationIndex = 1)
        }
        .flatMap { _ =>
          prevent = false
          spy.reset()
          HistoryProbe.afterPopStates(1) { spy.browserBack() }.map { _ =>
            asked.drop(2) shouldBe List(
              NavigationEvent[AppPage](LoginPage, HomePage, NavigationKind.Back, "/nope/not-a-route")
            )
            expectCurrent(router, HomePage, "/nope/not-a-route", navigationIndex = 0)
          }
        }
        .flatMap { _ =>
          HistoryProbe.afterPopStates(1) { spy.browserForward() }.map { _ =>
            asked.drop(3) shouldBe List(
              NavigationEvent[AppPage](HomePage, LoginPage, NavigationKind.Forward, "/hello/login")
            )
            expectCurrent(router, LoginPage, "/hello/login", navigationIndex = 1)
            spy.moves shouldBe Nil
          }
        }
    }
  }

  it("allows moves onto and off an entry without our index without asking the guard") {

    // An entry saved by Waypoint v10.0.0-M7 or older has no index of ours. E.g. the user had the
    // old version of the app open, then went to the new version's URL. The router can't tell
    // which way the browser went to or from such an entry, so it can't undo the move. So it
    // doesn't ask the guard.
    dom.window.history.pushState(serializePage(TextPage("foreign")), "", "/app/test/foreign") // old format

    var prevent = false
    var asked = List.empty[NavigationEvent[AppPage]]
    val router = makeRouter(preventNavigation = { ev =>
      asked = asked :+ ev
      EventStream.fromValue(prevent)
    }) // index 0, after the entry above
    prevent = true // From now on, the guard says no to everything it's asked about.

    HistorySpy.useAsync { spy =>
      HistoryProbe
        .afterPopStates(1) { spy.browserBack() }
        .map { _ =>
          asked shouldBe Nil
          withClue("onto: the page comes from the entry, which is saved again, without an index: ") {
            expectCurrent(router, TextPage("foreign"), "/app/test/foreign", navigationIndex = null)
          }
          spy.moves shouldBe Nil
        }
        .flatMap { _ =>
          HistoryProbe.afterPopStates(1) { spy.browserForward() }.map { _ =>
            asked shouldBe Nil
            withClue("off: the router is on an entry with our index again: ") {
              expectCurrent(router, LibraryPage(700), "/app/library/700", navigationIndex = 0)
            }
            spy.moves shouldBe Nil
          }
        }
        .flatMap { _ =>
          HistoryProbe.afterPopStates(1) { spy.browserBack() }.map { _ =>
            asked shouldBe Nil
            expectCurrent(router, TextPage("foreign"), "/app/test/foreign", navigationIndex = null)
          }
        }
        .flatMap { _ =>
          // A hash change from an entry without our index: the router doesn't know the new
          // entry's index either.
          HistoryProbe.afterPopStates(1) { dom.window.location.hash = "#section" }.map { _ =>
            asked shouldBe Nil
            expectCurrent(router, TextPage("foreign"), "/app/test/foreign#section", navigationIndex = null)
            spy.moves shouldBe Nil
          }
        }
        .flatMap { _ =>
          HistoryProbe.afterPopStates(1) { spy.browserBack() }.map { _ =>
            asked shouldBe Nil
            expectCurrent(router, TextPage("foreign"), "/app/test/foreign", navigationIndex = null)
            spy.moves shouldBe Nil

            withClue("the guard is still asked about the app's own navigations: ") {
              router.pushState(LoginPage)
              asked shouldBe List(
                NavigationEvent[AppPage](TextPage("foreign"), LoginPage, NavigationKind.Push, "/hello/login")
              )
              expectCurrent(router, TextPage("foreign"), "/app/test/foreign", navigationIndex = null)
              spy.moves shouldBe Nil
            }
          }
        }
    }
  }

  it("saves no index when the app replaces an entry without our index, and starts counting from 0 when it pushes from it") {

    dom.window.history.pushState(serializePage(LoginPage), "", "/hello/login") // old format

    var asked = List.empty[NavigationEvent[AppPage]]
    val router = makeRouter(preventNavigation = { ev =>
      asked = asked :+ ev
      EventStream.fromValue(false) // allow everything
    }) // index 0, after the entry above
    router.pushState(SignupPage) // index 1

    HistorySpy.useAsync { spy =>
      HistoryProbe
        .afterPopStates(2) { spy.browserBack(); spy.browserBack() }
        .map { _ =>
          expectCurrent(router, LoginPage, "/hello/login", navigationIndex = null)
          router.replaceState(TextPage("replaced"))
          asked shouldBe List(
            NavigationEvent[AppPage](LibraryPage(700), SignupPage, NavigationKind.Push, "/signup/test"),
            NavigationEvent[AppPage](SignupPage, LibraryPage(700), NavigationKind.Back, "/app/library/700"),
            NavigationEvent[AppPage](LoginPage, TextPage("replaced"), NavigationKind.Replace, "/app/test/replaced")
          )
          withClue("we don't know this entry's index, so we don't guess it: ") {
            expectCurrent(router, TextPage("replaced"), "/app/test/replaced", navigationIndex = null)
          }

          router.pushState(TextPage("pushed"))
          withClue("we don't know where this entry is, so we start counting from 0 again: ") {
            expectCurrent(router, TextPage("pushed"), "/app/test/pushed", navigationIndex = 0)
          }
          spy.moves shouldBe Nil
        }
    }
  }

  it("after moves onto and off an entry without our index, Back / Forward between entries with our index still ask the guard and undo correctly") {

    dom.window.history.pushState(serializePage(TextPage("foreign")), "", "/app/test/foreign") // old format

    var prevent = false
    var asked = List.empty[NavigationEvent[AppPage]]
    val router = makeRouter(preventNavigation = { ev =>
      asked = asked :+ ev
      EventStream.fromValue(prevent)
    }) // index 0, after the entry above
    router.pushState(LoginPage) // index 1
    router.pushState(SignupPage) // index 2

    HistorySpy.useAsync { spy =>
      HistoryProbe
        .afterPopStates(3) { spy.browserBack(); spy.browserBack(); spy.browserBack() }
        .flatMap { _ =>
          expectCurrent(router, TextPage("foreign"), "/app/test/foreign", navigationIndex = null)
          HistoryProbe.afterPopStates(3) { spy.browserForward(); spy.browserForward(); spy.browserForward() }
        }
        .map { _ =>
          asked.drop(2) shouldBe List(
            NavigationEvent[AppPage](SignupPage, LoginPage, NavigationKind.Back, "/hello/login"),
            NavigationEvent[AppPage](LoginPage, LibraryPage(700), NavigationKind.Back, "/app/library/700"),
            NavigationEvent[AppPage](LibraryPage(700), LoginPage, NavigationKind.Forward, "/hello/login"),
            NavigationEvent[AppPage](LoginPage, SignupPage, NavigationKind.Forward, "/signup/test")
          )
          expectCurrent(router, SignupPage, "/signup/test", navigationIndex = 2)
          spy.moves shouldBe Nil
        }
        .flatMap { _ =>
          prevent = true
          HistoryProbe.afterPopStatesSettle() { spy.browserBack() }.map { _ =>
            asked.drop(6) shouldBe List(
              NavigationEvent[AppPage](SignupPage, LoginPage, NavigationKind.Back, "/hello/login")
            )
            withClue("a prevented Back must be undone by going one entry forward: ") {
              spy.moves shouldBe List(1)
            }
            expectCurrent(router, SignupPage, "/signup/test", navigationIndex = 2)
          }
        }
    }
  }

  it("asks the guard about a move off an entry without our index that it couldn't route, and can undo it") {

    // The app stays on its page when it can't route the entry the browser moved to. The
    // browser's next move starts from that entry, which has no index of ours. That doesn't
    // matter: the undo goes from the entry the browser moves to, to the app's entry, and both
    // have our index.

    // A page saved by Waypoint v9, at a URL that no longer has a route, that no longer decodes.
    dom.window.history.pushState("{not a page", "", "/nope/not-a-route")

    var prevent = false
    var asked = List.empty[NavigationEvent[AppPage]]
    val router = makeRouter(preventNavigation = { ev => // the default routeFallback throws
      asked = asked :+ ev
      EventStream.fromValue(prevent)
    }) // index 0, after the entry above
    router.pushState(LoginPage) // index 1
    asked = Nil

    HistorySpy.useAsync { spy =>
      HistoryProbe
        .afterPopStates(1) { spy.browserGo(-2) }
        .flatMap { _ =>
          takeUnhandledErrors().map(_.getMessage) shouldBe List(
            "[Waypoint] Unable to deserialize history state: \"{not a page\"",
            s"Test router has no route for URL: $origin/nope/not-a-route"
          )
          withClue("a move onto an entry without our index doesn't ask the guard: ") {
            asked shouldBe Nil
          }
          withClue("the app could not follow, so it stays where it was: ") {
            router.currentPageSignal.now() shouldBe LoginPage
          }
          prevent = true // From now on, the guard says no to everything it's asked about.
          HistoryProbe.afterPopStates(2) { spy.browserForward() }
        }
        .map { _ =>
          withClue("compared with the app's entry, this is a Back: ") {
            asked shouldBe List(
              NavigationEvent[AppPage](LoginPage, LibraryPage(700), NavigationKind.Back, "/app/library/700")
            )
          }
          withClue("the undo goes from index 0 to the app's entry, index 1: ") {
            spy.moves shouldBe List(1)
          }
          expectCurrent(router, LoginPage, "/hello/login", navigationIndex = 1)
        }
    }
  }
}
