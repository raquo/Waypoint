package com.raquo.waypoint

import com.raquo.laminar.api.L._
import com.raquo.waypoint.fixtures.AppPage._
import com.raquo.waypoint.fixtures.{AppPage, FreshHistorySpec, HistoryProbe, RecordingGuard}
import com.raquo.waypoint.fixtures.RecordingGuard.Answer.{Allow, Defer, Prevent}
import com.raquo.waypoint.navigation.NavigationKind

import org.scalajs.dom

import scala.scalajs.js

/** Tests of router-initiated navigation (`pushState` / `replaceState`), and of the
  * `preventNavigation` guard as it applies to them.
  *
  * These run against the real History API of a real browser (see `jsEnv` in build.sbt). The test
  * bodies are synchronous, because a router-initiated navigation is applied synchronously, as long
  * as the guard resolves synchronously too. The spec is only async so that every test can start
  * from the same browser history, see [[FreshHistorySpec]].
  *
  * Browser-initiated navigation (Back / Forward / hash changes) is inherently asynchronous — the
  * browser delivers the `popstate` event on a later task — and is covered by
  * [[browser.BrowserNavigationSpec]] and its subclasses.
  */
class RouterSpec extends FreshHistorySpec {

  it("pushState and replaceState update the page, the URL, and the stamped history entry") {

    // The Selenium jsEnv serves the test bundle over http:// on a port assigned at runtime.
    // On a file:// origin every History API call in this suite would throw instead.
    origin should startWith("http://localhost:")

    val router = makeRouter()
    val entriesBefore = HistoryProbe.length

    expectCurrent(router, LibraryPage(700), "/app/library/700", navigationIndex = 0)

    router.pushState(LoginPage)

    expectCurrent(router, LoginPage, "/hello/login", navigationIndex = 1)
    HistoryProbe.length shouldBe (entriesBefore + 1) // pushState creates a history entry

    router.replaceState(LibraryPage(100))

    expectCurrent(router, LibraryPage(100), "/app/library/100", navigationIndex = 1)
    HistoryProbe.length shouldBe (entriesBefore + 1) // replaceState does not, and keeps the index
  }

  it("an async guard defers a navigation until it resolves, and then commits it") {

    val guardBus = new EventBus[Boolean]
    val router = makeRouter(preventNavigation = _ => guardBus.events)
    val entriesBefore = HistoryProbe.length

    router.pushState(LoginPage)

    // Nothing has happened yet: not the page, not the URL, and — importantly — not the history
    // entry. A router-initiated navigation must not touch history until the guard allows it.
    expectCurrent(router, LibraryPage(700), "/app/library/700", navigationIndex = 0)
    HistoryProbe.length shouldBe entriesBefore

    guardBus.emit(false) // allow

    expectCurrent(router, LoginPage, "/hello/login", navigationIndex = 1)
    HistoryProbe.length shouldBe (entriesBefore + 1)

    // The router is not left in a pending state: the next navigation is deferred to the guard
    // in exactly the same way.
    router.pushState(SignupPage)

    expectCurrent(router, LoginPage, "/hello/login", navigationIndex = 1)

    guardBus.emit(false)

    expectCurrent(router, SignupPage, "/signup/test", navigationIndex = 2)
  }

  it("an async guard that prevents a navigation does not block the navigations that follow it") {

    val guardBus = new EventBus[Boolean]
    val router = makeRouter(preventNavigation = _ => guardBus.events)
    val entriesBefore = HistoryProbe.length

    router.pushState(LoginPage)
    guardBus.emit(true) // prevent

    expectCurrent(router, LibraryPage(700), "/app/library/700", navigationIndex = 0)
    HistoryProbe.length shouldBe entriesBefore

    // The pending flag was released, so the next navigation is processed normally...
    router.pushState(SignupPage)
    guardBus.emit(false) // allow

    // ...and it takes index 1, i.e. the prevented navigation did not consume an index.
    expectCurrent(router, SignupPage, "/signup/test", navigationIndex = 1)
    HistoryProbe.length shouldBe (entriesBefore + 1)
  }

  it("a page title that fails does not stop the initial load, a push, or forcePage, and is reported") {

    // The title is not important enough to stop a navigation. If `getPageTitle` throws, the
    // router reports the error and keeps the current title.
    dom.document.title = "Before"
    val router = makeRouter(getPageTitle = { page =>
      if (page == LibraryPage(700) || page == LoginPage) {
        throw new Exception(s"Test title failed for $page")
      } else {
        page.toString
      }
    })

    expectCurrent(router, LibraryPage(700), "/app/library/700", navigationIndex = 0)
    dom.document.title shouldBe "Before"
    takeUnhandledErrors().map(_.getMessage) shouldBe List("Test title failed for LibraryPage(700)")

    router.pushState(SignupPage)
    expectCurrent(router, SignupPage, "/signup/test", navigationIndex = 1)
    dom.document.title shouldBe "SignupPage"

    router.pushState(LoginPage)
    expectCurrent(router, LoginPage, "/hello/login", navigationIndex = 2)
    dom.document.title shouldBe "SignupPage"
    takeUnhandledErrors().map(_.getMessage) shouldBe List("Test title failed for LoginPage")

    router.forcePage(LibraryPage(700))
    router.currentPageSignal.now() shouldBe LibraryPage(700)
    dom.document.title shouldBe "SignupPage"
    takeUnhandledErrors().map(_.getMessage) shouldBe List("Test title failed for LibraryPage(700)")
  }

  it("gets the page title only for navigations that the guard allows") {

    var titlesAsked = List.empty[AppPage]
    val guard = new RecordingGuard(_ => Allow)
    guard.answer = _ => Prevent
    val router = makeRouter(
      preventNavigation = guard,
      getPageTitle = { page =>
        titlesAsked = titlesAsked :+ page
        if (page == LoginPage) {
          throw new Exception(s"Test title failed for $page")
        } else {
          page.toString
        }
      }
    )
    titlesAsked shouldBe List(LibraryPage(700)) // the initial load
    titlesAsked = Nil

    router.pushState(LoginPage)
    router.replaceState(LoginPage)
    withClue("a prevented navigation must not get the title, or report its error: ") {
      titlesAsked shouldBe Nil
      takeUnhandledErrors() shouldBe Nil
    }
    expectCurrent(router, LibraryPage(700), "/app/library/700", navigationIndex = 0)

    guard.answer = _ => Allow
    router.pushState(LoginPage)
    titlesAsked shouldBe List(LoginPage)
    takeUnhandledErrors().map(_.getMessage) shouldBe List("Test title failed for LoginPage")
    expectCurrent(router, LoginPage, "/hello/login", navigationIndex = 1)
  }

  it("an async guard stream that errors fails open, reports the error, and does not wedge the router") {

    // A guard that *emits an error* (as opposed to answering true/false) is treated like a guard
    // that throws synchronously: the navigation is allowed (fail open, matching the synchronous
    // path), the error is surfaced as an unhandled Airstream error rather than swallowed, and the
    // pending navigation is resolved so the router is not blocked forever.
    val err = new Exception("guard boom")
    val guardBus = new EventBus[Boolean]
    val router = makeRouter(preventNavigation = _ => guardBus.events)
    val entriesBefore = HistoryProbe.length

    router.pushState(LoginPage)

    // Still pending — nothing has committed while the guard has neither answered nor errored.
    expectCurrent(router, LibraryPage(700), "/app/library/700", navigationIndex = 0)
    HistoryProbe.length shouldBe entriesBefore

    guardBus.writer.onError(err) // the guard stream errors instead of answering

    // Fail open: the navigation is committed, not blocked...
    expectCurrent(router, LoginPage, "/hello/login", navigationIndex = 1)
    HistoryProbe.length shouldBe (entriesBefore + 1)

    // ...and the error is reported, not silently dropped.
    takeUnhandledErrors() shouldBe List(err)

    // The router is not wedged: a following navigation is deferred to the guard as usual, and
    // commits once the guard answers.
    router.pushState(SignupPage)
    expectCurrent(router, LoginPage, "/hello/login", navigationIndex = 1) // still pending
    guardBus.emit(false) // allow
    expectCurrent(router, SignupPage, "/signup/test", navigationIndex = 2)
  }

  it("a guard can prevent pushState conditionally, letting other navigations through") {

    val router = makeRouter(preventNavigation = ev => EventStream.fromValue(ev.toPage == LoginPage))
    val entriesBefore = HistoryProbe.length

    router.pushState(LoginPage) // prevented

    expectCurrent(router, LibraryPage(700), "/app/library/700", navigationIndex = 0)
    HistoryProbe.length shouldBe entriesBefore

    router.pushState(SignupPage) // allowed

    expectCurrent(router, SignupPage, "/signup/test", navigationIndex = 1)
    HistoryProbe.length shouldBe (entriesBefore + 1)

    router.pushState(LoginPage) // prevented again, this time from a different page

    expectCurrent(router, SignupPage, "/signup/test", navigationIndex = 1)
    HistoryProbe.length shouldBe (entriesBefore + 1)

    router.pushState(LibraryPage(100)) // still allowed

    expectCurrent(router, LibraryPage(100), "/app/library/100", navigationIndex = 2)
  }

  it("a guard can prevent replaceState conditionally, leaving the current history entry intact") {

    val router = makeRouter(preventNavigation = ev => EventStream.fromValue(ev.toPage == LoginPage))
    val entriesBefore = HistoryProbe.length

    router.replaceState(LoginPage) // prevented

    // A prevented replaceState must not have overwritten the entry we are standing on.
    expectCurrent(router, LibraryPage(700), "/app/library/700", navigationIndex = 0)
    HistoryProbe.length shouldBe entriesBefore

    router.replaceState(SignupPage) // allowed

    expectCurrent(router, SignupPage, "/signup/test", navigationIndex = 0) // replace keeps the index
    HistoryProbe.length shouldBe entriesBefore

    router.pushState(LoginPage) // prevented

    expectCurrent(router, SignupPage, "/signup/test", navigationIndex = 0)
    HistoryProbe.length shouldBe entriesBefore
  }

  it("lets a navigation requested while a guard is pending supersede the pending one") {

    val guard = new RecordingGuard(_ => Allow)
    guard.answer = _ => Defer
    val router = makeRouter(preventNavigation = guard)

    val entriesBefore = HistoryProbe.length

    router.pushState(LoginPage) // pending

    // Each new request takes over from the one before it, and is put to the guard in its own
    // right — the app is asked about the navigation that is actually being attempted now.
    router.pushState(SignupPage)
    router.replaceState(TextPage("superseded"))
    router.pushState(LibraryPage(100))

    // None of them was committed, so each one is a move away from the same page.
    guard.asked shouldBe List(
      NavigationEvent[AppPage](LibraryPage(700), LoginPage, NavigationKind.Push, "/hello/login"),
      NavigationEvent[AppPage](LibraryPage(700), SignupPage, NavigationKind.Push, "/signup/test"),
      NavigationEvent[AppPage](LibraryPage(700), TextPage("superseded"), NavigationKind.Replace, "/app/test/superseded"),
      NavigationEvent[AppPage](LibraryPage(700), LibraryPage(100), NavigationKind.Push, "/app/library/100")
    )
    val askedBeforeAnswer = guard.asked

    // Superseding a navigation is not the same as performing it: nothing has been committed.
    expectCurrent(router, LibraryPage(700), "/app/library/700", navigationIndex = 0)
    HistoryProbe.length shouldBe entriesBefore

    guard.bus.emit(false) // allow

    // Only the last request survives to be acted on. The three it superseded leave no trace at
    // all — not one extra history entry between them, not a consumed index, and not the
    // `replaceState` among them overwriting the entry we were standing on.
    expectCurrent(router, LibraryPage(100), "/app/library/100", navigationIndex = 1)
    HistoryProbe.length shouldBe (entriesBefore + 1)

    // The answer didn't make the router ask the guard again.
    guard.asked shouldBe askedBeforeAnswer

    // And the router is not left pending: the next navigation goes through the guard as usual.
    router.pushState(SignupPage)
    guard.asked.drop(askedBeforeAnswer.size) shouldBe List(
      NavigationEvent[AppPage](LibraryPage(100), SignupPage, NavigationKind.Push, "/signup/test")
    )
    expectCurrent(router, LibraryPage(100), "/app/library/100", navigationIndex = 1)

    guard.bus.emit(false)
    expectCurrent(router, SignupPage, "/signup/test", navigationIndex = 2)
  }

  it("ignores an answer that arrives from a superseded navigation's guard") {

    val firstGuard = new EventBus[Boolean]
    val secondGuard = new EventBus[Boolean]
    var guardCalls = 0
    val router = makeRouter(preventNavigation = { _ =>
      guardCalls += 1
      if (guardCalls == 1) firstGuard.events else secondGuard.events
    })

    val entriesBefore = HistoryProbe.length

    router.pushState(LoginPage) // pending on the first guard
    router.pushState(SignupPage) // supersedes it; pending on the second

    // The app answers the question it was asked first — a modal it had already taken off screen,
    // a server response that arrived too late. The navigation it refers to no longer exists, so
    // the answer can not be acted on, in either direction.
    firstGuard.emit(false)

    expectCurrent(router, LibraryPage(700), "/app/library/700", navigationIndex = 0)
    HistoryProbe.length shouldBe entriesBefore

    firstGuard.emit(true)

    expectCurrent(router, LibraryPage(700), "/app/library/700", navigationIndex = 0)

    // The surviving navigation is still pending, and still answerable.
    secondGuard.emit(false)

    expectCurrent(router, SignupPage, "/signup/test", navigationIndex = 1)
    HistoryProbe.length shouldBe (entriesBefore + 1)
  }

  it("does not act on a navigation that is superseded while its own guard is mid-emit") {

    // A guard's answer could reach the router after the navigation it was about has been
    // superseded — here by an app that reacts to the very same event by navigating. Acting on
    // that answer would commit a navigation the router had already abandoned, on top of the one
    // that replaced it.
    val guardBus = new EventBus[Boolean]
    val router = makeRouter(preventNavigation = _ => guardBus.events)
    val entriesBefore = HistoryProbe.length

    // Subscribed before the router's own guard subscription, so it runs first when the bus emits.
    guardBus.events.foreach { _ =>
      if (router.currentPageSignal.now() != SignupPage) {
        router.pushState(SignupPage)
      }
    }(using testOwner)

    router.pushState(LoginPage) // pending on the same bus

    guardBus.emit(false)

    // SignupPage is the navigation that superseded LoginPage, and the only one that may be acted
    // on: one entry, one index, and no trace of the navigation it replaced.
    expectCurrent(router, SignupPage, "/signup/test", navigationIndex = 1)
    HistoryProbe.length shouldBe (entriesBefore + 1)
  }

  it("unsubscribes from a guard's stream once it is superseded, and once it is answered") {

    // This is the only signal a guard gets that its question has been withdrawn. A guard that puts
    // a confirmation dialog on screen when its stream starts takes it down again when the stream
    // stops, so the dialog has to stop when the navigation it was asking about is abandoned —
    // otherwise the user is left looking at a question about a navigation that is no longer
    // happening, and answering it does nothing.
    var startedFor = List.empty[AppPage]
    var stops = 0
    var answer: Option[Boolean => Unit] = None

    val router = makeRouter(preventNavigation = { ev =>
      EventStream.fromCustomSource[Boolean](
        start = (fireValue, _, _, _) => {
          startedFor = startedFor :+ ev.toPage
          answer = Some(fireValue)
        },
        stop = _ => stops += 1
      )
    })

    router.pushState(LoginPage)

    startedFor shouldBe List(LoginPage)
    stops shouldBe 0

    router.pushState(SignupPage)

    startedFor shouldBe List(LoginPage, SignupPage)
    withClue("the superseded navigation's guard must be torn down: ") {
      stops shouldBe 1
    }

    // Answering tears down the surviving one too, rather than leaving it subscribed for the life
    // of the router's owner.
    answer.get(false)

    expectCurrent(router, SignupPage, "/signup/test", navigationIndex = 1)
    withClue("an answered navigation's guard must be torn down as well: ") {
      stops shouldBe 2
    }
  }

  it("unsubscribes from a guard's stream that answers as soon as it starts") {

    // Then the guard answers before the router has the stream's subscription.
    var stops = 0
    val router = makeRouter(preventNavigation = { _ =>
      EventStream.fromCustomSource[Boolean](
        start = (fireValue, _, _, _) => fireValue(false),
        stop = _ => stops += 1
      )
    })

    router.pushState(LoginPage)
    expectCurrent(router, LoginPage, "/hello/login", navigationIndex = 1)
    stops shouldBe 1
  }

  // -- Initial load on an entry that already has state (e.g. after a reload)

  it("on load, keeps the index already saved in the current entry") {
    dom.window.history.pushState(ourState(5, serializePage(LoginPage)), "", "/hello/login")
    val router = reloadRouter()
    expectCurrent(router, LoginPage, "/hello/login", navigationIndex = 5)

    router.pushState(SignupPage)
    expectCurrent(router, SignupPage, "/signup/test", navigationIndex = 6)
  }

  it("on load, keeps the index of an entry whose page no longer decodes, and routes from the URL") {
    dom.window.history.pushState(ourState(5, "{not a page"), "", "/hello/login")
    val router = reloadRouter()
    takeUnhandledErrors().map(_.getMessage) shouldBe List("""[Waypoint] Unable to deserialize history state: {"waypoint":{"index":5,"page":"{not a page"}}""")
    expectCurrent(router, LoginPage, "/hello/login", navigationIndex = 5)
    router.pushState(SignupPage)
    expectCurrent(router, SignupPage, "/signup/test", navigationIndex = 6)
  }

  it("on load on a URL that matches no route, saves the fallback page, and sets its title") {
    dom.document.title = "Before"
    val router = makeRouter(
      routeFallback = _ => HomePage,
      initialRelativeUrl = "/nope/not-a-route"
    )
    expectCurrent(router, HomePage, "/nope/not-a-route", navigationIndex = 0)
    dom.document.title shouldBe "HomePage"
  }

  it("on load, keeps the index of a fallback page's entry") {
    dom.window.history.pushState(ourState(5, serializePage(HomePage)), "", "/nope/not-a-route")
    val router = reloadRouter(routeFallback = _ => HomePage)
    expectCurrent(router, HomePage, "/nope/not-a-route", navigationIndex = 5)

    router.pushState(SignupPage)
    expectCurrent(router, SignupPage, "/signup/test", navigationIndex = 6)
  }

  it("on load on an entry with state that is not ours, saves its own state without an index") {
    // The router doesn't know where this entry is relative to the entries around it, so it
    // doesn't guess its index. (Unlike a new entry with null state, which starts from 0.)
    dom.window.history.pushState("someone-else's-state", "", "/hello/login")
    val first = reloadRouter(owner = newOwner())
    takeUnhandledErrors().map(_.getMessage) shouldBe List("[Waypoint] Unable to deserialize history state: \"someone-else's-state\"")
    expectCurrent(first, LoginPage, "/hello/login", navigationIndex = null)

    // A string is read as a page saved by Waypoint v10.0.0-M7 or older, so it fails to decode.
    // An object without our field is just someone else's state: nothing of ours to decode, no error.
    dom.window.history.pushState(js.Dynamic.literal(foo = 1), "", "/signup/test")
    val second = reloadRouter(owner = newOwner())
    takeUnhandledErrors() shouldBe Nil
    expectCurrent(second, SignupPage, "/signup/test", navigationIndex = null)

    withClue("a replace on such an entry keeps it without an index: ") {
      second.replaceState(TextPage("replaced"))
      expectCurrent(second, TextPage("replaced"), "/app/test/replaced", navigationIndex = null)
    }
    withClue("a push from such an entry starts counting from 0 again: ") {
      second.pushState(LoginPage)
      expectCurrent(second, LoginPage, "/hello/login", navigationIndex = 0)
    }
  }

  it("on load, reads our index and page even if other code added fields to the state, and then saves only ours") {
    val notePage = NotePage(libraryId = 1, noteId = 2, scrollPosition = 500)
    dom.window.history.pushState(
      js.Dynamic.literal(foo = 1, waypoint = js.Dynamic.literal(index = 5, page = serializePage(notePage))),
      "",
      "/app/library/1/note/2"
    )
    val router = reloadRouter()
    withClue("the page comes from the state, and the entry now has only our field: ") {
      expectCurrent(router, notePage, "/app/library/1/note/2", navigationIndex = 5)
    }
  }

  it("on load on an entry whose field of ours is broken, reports it, and saves its own state without an index") {
    dom.window.history.pushState(js.Dynamic.literal(waypoint = "hello"), "", "/hello/login")
    val router = reloadRouter()
    takeUnhandledErrors().map(_.getMessage) shouldBe List(
      """[Waypoint] Unable to deserialize history state: {"waypoint":"hello"}"""
    )
    expectCurrent(router, LoginPage, "/hello/login", navigationIndex = null)
  }

  it("after the initial load fails, navigates without asking the guard") {

    // The initial URL matches no route, and `routeFallback` throws, so the app has no page.
    // There's nothing to leave, so the guard isn't asked.
    var guardCalls = 0
    val router = makeRouter(
      initialRelativeUrl = "/nope/not-a-route", // `routeFallback` throws
      preventNavigation = _ => {
        guardCalls += 1
        EventStream.fromValue(false)
      }
    )
    router.currentPageSignal.tryNow().isFailure shouldBe true

    router.pushState(SignupPage)
    expectCurrent(router, SignupPage, "/signup/test", navigationIndex = 1)
    guardCalls shouldBe 0

    // Now that the app has a page, the guard is asked as usual.
    router.pushState(LoginPage)
    expectCurrent(router, LoginPage, "/hello/login", navigationIndex = 2)
    guardCalls shouldBe 1
  }

  it("if pushState throws, reports the error, and stays on the current page and history entry") {
    dom.document.title = "Before"
    val router = makeRouter()
    router.pushState(LoginPage) // index 1
    val entriesBefore = HistoryProbe.length

    withThrowingHistoryMethod("pushState") {
      router.pushState(SignupPage)
    }
    takeUnhandledErrors().map(_.getMessage) shouldBe List("Test pushState failed")
    expectCurrent(router, LoginPage, "/hello/login", navigationIndex = 1)
    HistoryProbe.length shouldBe entriesBefore
    dom.document.title shouldBe "LoginPage"

    withClue("the router still counts from the entry it's on: ") {
      router.pushState(SignupPage)
      expectCurrent(router, SignupPage, "/signup/test", navigationIndex = 2)
    }
  }

  it("if replaceState throws, reports the error, and stays on the current page") {
    val router = makeRouter()
    router.pushState(LoginPage) // index 1

    withThrowingHistoryMethod("replaceState") {
      router.replaceState(SignupPage)
    }
    takeUnhandledErrors().map(_.getMessage) shouldBe List("Test replaceState failed")
    expectCurrent(router, LoginPage, "/hello/login", navigationIndex = 1)
    dom.document.title shouldBe "LoginPage"

    router.replaceState(SignupPage)
    expectCurrent(router, SignupPage, "/signup/test", navigationIndex = 1)
  }

  it("if replaceState throws on initial load, reports the error, and still starts on the page") {

    // The browser is on the initial entry whether or not we could write our state in it, so the
    // app starts on its page, like a Back / Forward whose write fails.
    val guard = new RecordingGuard(_ => Allow)
    val router = withThrowingHistoryMethod("replaceState") {
      makeRouter(
        initialRelativeUrl = "/hello/login",
        preventNavigation = guard
      )
    }
    takeUnhandledErrors().map(_.getMessage) shouldBe List("Test replaceState failed")
    router.currentPageSignal.now() shouldBe LoginPage
    dom.window.location.href shouldBe (origin + "/hello/login")
    dom.document.title shouldBe "LoginPage"
    withClue("the entry keeps the null state it was loaded with: ") {
      HistoryProbe.state shouldBe (null: js.Any)
    }

    withClue("the app has a page, so the guard is asked as usual, and the push counts from the initial entry: ") {
      router.pushState(SignupPage)
      guard.asked shouldBe List(
        NavigationEvent[AppPage](LoginPage, SignupPage, NavigationKind.Push, "/signup/test")
      )
      expectCurrent(router, SignupPage, "/signup/test", navigationIndex = 1)
    }
  }
}
