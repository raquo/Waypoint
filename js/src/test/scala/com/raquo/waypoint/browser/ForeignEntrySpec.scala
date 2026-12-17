package com.raquo.waypoint.browser

import com.raquo.laminar.api.L._
import com.raquo.waypoint.NavigationEvent
import com.raquo.waypoint.fixtures.{AppPage, HistoryProbe, HistorySpy}
import com.raquo.waypoint.fixtures.AppPage._
import com.raquo.waypoint.navigation.NavigationKind
import org.scalajs.dom

import scala.scalajs.js

/** Entries without valid state of ours: hash change entries that the browser creates, entries
  * whose state other code replaced, and entries whose state we can't decode.
  *
  * See [[BrowserNavigationSpec]] for how these tests work.
  */
class ForeignEntrySpec extends BrowserNavigationSpec {

  it("recognizes its own undo even when it lands on an entry without our index") {

    // If other code replaced the state of the entry the app is on, there is no index on it to
    // match an undo against — only the URL. Without that match the router would read its own
    // undo as a fresh hash change, prevent that too, and bounce backwards until it fell out
    // of the document.
    var prevent = false
    val router = makeRouter(
      preventNavigation = _ => EventStream.fromValue(prevent)
    )

    router.currentPageSignal.now() shouldBe LibraryPage(700)
    dom.window.history.replaceState(null, "", "/app/library/700")

    HistorySpy.useAsync { spy =>
      prevent = true
      HistoryProbe
        .afterPopStates(2) { dom.window.location.hash = "#section" }
        .map { _ =>
          spy.moves shouldBe List(-1)
          dom.window.location.href shouldBe (origin + "/app/library/700")
          router.currentPageSignal.now() shouldBe LibraryPage(700)
        }
    }
  }

  it("recognizes its own undo landing on an entry without our index, even if the browser changed the URL that the app pushed") {

    // The browser stores `?query=it's` as `?query=it%27s`. So when the undo lands, the
    // entry's URL is not the URL that the router pushed. The router must still recognize it.
    //
    // Only the first navigation is prevented. If the router misreads its own undo as a new
    // hash change, it then commits it instead of undoing again, so the browser doesn't keep
    // going back past the start of the test.
    var asked = List.empty[NavigationEvent[AppPage]]
    val router = makeRouter(preventNavigation = { ev =>
      asked = asked :+ ev
      EventStream.fromValue(asked.size == 2) // only the hash change is prevented
    })

    router.pushState(SearchPage("it's")) // index 1
    expectCurrent(router, SearchPage("it's"), "/search?query=it%27s", navigationIndex = 1)
    // Other code replaced the state of the entry the app is on, so our index is gone.
    dom.window.history.replaceState(null, "", dom.window.location.href)

    HistorySpy.useAsync { spy =>
      HistoryProbe
        .afterPopStates(2) { dom.window.location.hash = "#section" } // the hash change, and our undo of it
        .map { _ =>
          asked shouldBe List(
            NavigationEvent[AppPage](
              fromPage = LibraryPage(700),
              toPage = SearchPage("it's"),
              kind = NavigationKind.Push,
              toRelativeUrl = "/search?query=it's"
            ),
            NavigationEvent[AppPage](
              fromPage = SearchPage("it's"),
              toPage = SearchPage("it's"),
              kind = NavigationKind.HashChange,
              toRelativeUrl = "/search?query=it%27s#section"
            )
          )
          spy.moves shouldBe List(-1)
          router.currentPageSignal.now() shouldBe SearchPage("it's")
          dom.window.location.href shouldBe (origin + "/search?query=it%27s")
          HistoryProbe.navigationIndex shouldBe None // the undo landed, and nothing was saved

          // The router still knows that the app is on index 1.
          router.pushState(LoginPage)
          expectCurrent(router, LoginPage, "/hello/login", navigationIndex = 2)
        }
    }
  }

  it("treats Forward to an entry without our index that has the app's URL as a new entry, not as the app's entry") {

    // An entry without our index counts as the app's entry only if it has the app's URL and
    // our undo is on its way. Otherwise it's a new entry, even if it has the app's URL, e.g.
    // one that other code added with `history.pushState`.
    val router = makeRouter()
    router.pushState(LoginPage) // index 1
    dom.window.history.pushState("modal", "", "/hello/login")

    HistorySpy.useAsync { spy =>
      HistoryProbe
        .afterPopStates(1) { spy.browserBack() }
        .flatMap { _ =>
          expectCurrent(router, LoginPage, "/hello/login", navigationIndex = 1)
          HistoryProbe.afterPopStates(1) { spy.browserForward() }
        }
        .map { _ =>
          // The router saves its state into the entry, like for a hash change.
          expectCurrent(router, LoginPage, "/hello/login", navigationIndex = 2)
          withClue("the other code's state is not a page that we can decode: ") {
            takeUnhandledErrors().map(_.getMessage) shouldBe List(
              "[Waypoint] Unable to deserialize history state: \"modal\""
            )
          }
          router.pushState(SignupPage)
          expectCurrent(router, SignupPage, "/signup/test", navigationIndex = 3)
          spy.moves shouldBe Nil
        }
    }
  }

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
    // Airstream unhandled errors, and re-stamps the entry so a later back / forward decodes it.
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
          // and expectCurrent also confirms the entry was saved again with index 1 and LoginPage.
          expectCurrent(router, LoginPage, "/hello/login", navigationIndex = 1)

          withClue("the decode failure must be reported exactly once, and not swallowed: ") {
            takeUnhandledErrors().map(_.getMessage) shouldBe List(
              "[Waypoint] Unable to deserialize history state: \"undecodable-state-without-index\""
            )
          }

          withClue("an allowed recovery must not move the browser: ") {
            spy.moves shouldBe Nil
          }

          // Not wedged: an ordinary navigation still works, building on the recovered index.
          router.pushState(SignupPage)
          expectCurrent(router, SignupPage, "/signup/test", navigationIndex = 2)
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
        withClue("without our index, we can't tell this is a Back, so we treat it like a hash change: ") {
          asked shouldBe List(
            NavigationEvent[AppPage](LibraryPage(700), notePage, NavigationKind.Push, "/app/library/1/note/2"),
            NavigationEvent[AppPage](notePage, SignupPage, NavigationKind.Push, "/signup/test"),
            NavigationEvent[AppPage](SignupPage, notePage, NavigationKind.HashChange, "/app/library/1/note/2")
          )
        }
        // The page comes from the state, with its `scrollPosition`. The entry now has our index
        // (the guessed one) and the page in the current format.
        expectCurrent(router, notePage, "/app/library/1/note/2", navigationIndex = 3)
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

  it("completes a Back even if the page fails to encode, reports the error, and leaves the entry as it was") {

    // The browser has already moved, so the router must still show the page and update its index.
    // Only saving the page into the entry fails.
    var failEncoding = false
    var asked = List.empty[NavigationEvent[AppPage]]
    val router = makeRouter(
      preventNavigation = { ev =>
        asked = asked :+ ev
        EventStream.fromValue(false) // allow everything
      },
      codecSerializePage = page => {
        if (failEncoding && page == LoginPage) {
          throw new Exception("Test codec failed to encode LoginPage")
        } else {
          serializePage(page)
        }
      }
    )

    router.pushState(LoginPage) // index 1
    // Save entry 1's page in an "old format" that still decodes (extra spaces), so that we can
    // see whether the router wrote into this entry or not.
    val oldState = ourState(1, " " + serializePage(LoginPage))
    dom.window.history.replaceState(oldState, "", "/hello/login")
    router.pushState(SignupPage) // index 2

    failEncoding = true

    HistorySpy.useAsync { spy =>
      HistoryProbe
        .afterPopStates(1) { spy.browserBack() }
        .map { _ =>
          router.currentPageSignal.now() shouldBe LoginPage
          dom.window.location.href shouldBe (origin + "/hello/login")
          withClue("the entry must keep its old state, since encoding failed: ") {
            HistoryProbe.stateJson shouldBe js.JSON.stringify(oldState)
          }
          takeUnhandledErrors().map(_.getMessage) shouldBe List("Test codec failed to encode LoginPage")
          spy.moves shouldBe Nil
        }
        .flatMap { _ =>
          // The router has the right index: Forward is still a Forward, and works normally.
          failEncoding = false
          HistoryProbe.afterPopStates(1) { spy.browserForward() }.map { _ =>
            asked shouldBe List(
              NavigationEvent[AppPage](LibraryPage(700), LoginPage, NavigationKind.Push, "/hello/login"),
              NavigationEvent[AppPage](LoginPage, SignupPage, NavigationKind.Push, "/signup/test"),
              NavigationEvent[AppPage](SignupPage, LoginPage, NavigationKind.Back, "/hello/login"),
              NavigationEvent[AppPage](LoginPage, SignupPage, NavigationKind.Forward, "/signup/test")
            )
            expectCurrent(router, SignupPage, "/signup/test", navigationIndex = 2)
            spy.moves shouldBe Nil
          }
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
    var asked = List.empty[NavigationEvent[AppPage]]
    val router = makeRouter(preventNavigation = { ev =>
      asked = asked :+ ev
      guardBus.events
    }) // the default routeFallback throws

    // An entry that other code added, at a URL that matches no route.
    dom.window.history.pushState(null, "", "/nope/not-a-route")

    router.pushState(LoginPage) // index 1, added after the entry above
    guardBus.emit(false)
    expectCurrent(router, LoginPage, "/hello/login", navigationIndex = 1)

    router.pushState(SignupPage) // pending
    asked shouldBe List(
      NavigationEvent[AppPage](LibraryPage(700), LoginPage, NavigationKind.Push, "/hello/login"),
      NavigationEvent[AppPage](LoginPage, SignupPage, NavigationKind.Push, "/signup/test")
    )

    HistorySpy.useAsync { spy =>
      HistoryProbe
        .afterPopStates(1) { spy.browserBack() }
        .map { _ =>
          withClue("no route for the entry, and routeFallback threw: ") {
            takeUnhandledErrors().map(_.getMessage) shouldBe List(
              s"Test router has no route for URL: $origin/nope/not-a-route"
            )
          }
          withClue("the guard must not be asked about an entry the app can't route: ") {
            asked shouldBe List(
              NavigationEvent[AppPage](LibraryPage(700), LoginPage, NavigationKind.Push, "/hello/login"),
              NavigationEvent[AppPage](LoginPage, SignupPage, NavigationKind.Push, "/signup/test")
            )
          }

          // The pending push's late answer must be ignored.
          guardBus.emit(false)
          router.currentPageSignal.now() shouldBe LoginPage
          dom.window.location.href shouldBe (origin + "/nope/not-a-route")
          spy.moves shouldBe Nil

          // The entry has no index, so the router guesses that the browser went one entry
          // forward, as for a hash change. (It really went one entry back.)
          router.pushState(TextPage("after"))
          asked.drop(2) shouldBe List(
            NavigationEvent[AppPage](LoginPage, TextPage("after"), NavigationKind.Push, "/app/test/after")
          )
          guardBus.emit(false)
          expectCurrent(router, TextPage("after"), "/app/test/after", navigationIndex = 3)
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

  it("undoes a prevented Back onto an entry without our index by going forward") {

    // Other code added an entry with its own state (here: a page saved by Waypoint v9, so
    // there's no decode error). It has no index of ours, so the router can't tell from the
    // entry which way the browser went.
    var prevent = false
    var asked = List.empty[NavigationEvent[AppPage]]
    val router = makeRouter(preventNavigation = { ev =>
      asked = asked :+ ev
      EventStream.fromValue(prevent)
    })

    dom.window.history.pushState(serializePage(TextPage("foreign")), "", "/app/test/foreign") // v9 format
    router.pushState(LoginPage) // index 1, added after the entry above
    expectCurrent(router, LoginPage, "/hello/login", navigationIndex = 1)

    HistorySpy.useAsync { spy =>
      prevent = true
      HistoryProbe
        .afterPopStatesSettle() { spy.browserBack() }
        .map { _ =>
          asked shouldBe List(
            NavigationEvent[AppPage](LibraryPage(700), LoginPage, NavigationKind.Push, "/hello/login"),
            NavigationEvent[AppPage](LoginPage, TextPage("foreign"), NavigationKind.Back, "/app/test/foreign")
          )
          withClue("the user went Back, so the undo must go forward: ") {
            spy.moves shouldBe List(1)
          }
          expectCurrent(router, LoginPage, "/hello/login", navigationIndex = 1)
        }
    }
  }

  it("after an allowed Back onto an entry without our index, going Forward is a Forward, and undoing it goes back") {

    var prevent = false
    var asked = List.empty[NavigationEvent[AppPage]]
    val router = makeRouter(preventNavigation = { ev =>
      asked = asked :+ ev
      EventStream.fromValue(prevent)
    })

    dom.window.history.pushState(serializePage(TextPage("foreign")), "", "/app/test/foreign") // v9 format
    router.pushState(LoginPage) // index 1, added after the entry above

    HistorySpy.useAsync { spy =>
      HistoryProbe
        .afterPopStates(1) { spy.browserBack() }
        .map { _ =>
          router.currentPageSignal.now() shouldBe TextPage("foreign")
          dom.window.location.href shouldBe (origin + "/app/test/foreign")
          spy.moves shouldBe Nil
        }
        .flatMap { _ =>
          prevent = true
          HistoryProbe.afterPopStatesSettle() { spy.browserForward() }.map { _ =>
            asked.drop(2) shouldBe List(
              NavigationEvent[AppPage](TextPage("foreign"), LoginPage, NavigationKind.Forward, "/hello/login")
            )
            withClue("the user went Forward, so the undo must go back: ") {
              spy.moves shouldBe List(-1)
            }
            router.currentPageSignal.now() shouldBe TextPage("foreign")
            dom.window.location.href shouldBe (origin + "/app/test/foreign")
          }
        }
    }
  }
}
