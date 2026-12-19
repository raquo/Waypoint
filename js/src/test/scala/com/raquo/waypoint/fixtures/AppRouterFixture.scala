package com.raquo.waypoint.fixtures

import com.raquo.laminar.api.L._
import com.raquo.waypoint._
import com.raquo.waypoint.fixtures.AppPage._
import org.scalactic
import org.scalajs.dom
import org.scalatest.{Assertion, Suite}
import org.scalatest.matchers.should.Matchers
import upickle.default._

import scala.scalajs.js

/** Routes, a router factory, and whole-state assertions shared by the navigation specs.
  *
  * The entire test suite runs in a single browser page, and therefore shares a single session
  * history, so this fixture is built around keeping tests independent in spite of that.
  * Specs that need a known history to start from extend [[FreshHistorySpec]].
  */
trait AppRouterFixture
extends Matchers
with PerTestOwner { this: Suite =>

  protected val libraryRoute: Route[LibraryPage, Int] = Route[LibraryPage, Int](
    encode = _.libraryId,
    decode = arg => LibraryPage(libraryId = arg),
    pattern = root / "app" / "library" / segment[Int]
  )

  protected val textRoute: Route[TextPage, String] = Route[TextPage, String](
    encode = _.text,
    decode = arg => TextPage(text = arg),
    pattern = root / "app" / "test" / segment[String]
  )

  protected val noteRoute: Route[NotePage, (Int, Int)] = Route[NotePage, (Int, Int)](
    encode = page => (page.libraryId, page.noteId),
    decode = args => NotePage(libraryId = args._1, noteId = args._2, scrollPosition = 0),
    pattern = root / "app" / "library" / segment[Int] / "note" / segment[Int]
  )

  protected val searchRoute: Route[SearchPage, String] = Route.onlyQuery[SearchPage, String](
    encode = page => page.query,
    decode = arg => SearchPage(arg),
    pattern = (root / "search") ? param[String]("query")
  )

  /** Like [[searchRoute]], but the page also has data that isn't in the URL. */
  protected val searchResultsRoute: Route[SearchResultsPage, String] = Route.onlyQuery[SearchResultsPage, String](
    encode = page => page.query,
    decode = arg => SearchResultsPage(arg, scrollPosition = 0),
    pattern = (root / "search" / "results") ? param[String]("query")
  )

  protected val loginRoute: Route[LoginPage.type, Unit] = Route.static(LoginPage, root / "hello" / "login")

  protected val signupRoute: Route[SignupPage.type, Unit] = Route.static(SignupPage, root / "signup" / "test")

  protected val routes: List[Route[? <: AppPage, ?]] = List(
    libraryRoute,
    textRoute,
    noteRoute,
    searchRoute,
    searchResultsRoute,
    loginRoute,
    signupRoute
  )

  /** Real origin of the test page. Under Selenium it includes the port of the server that serves
    * the test bundle, which is assigned at runtime, so tests must never hardcode it.
    */
  protected lazy val origin: String = dom.window.location.origin

  protected def serializePage(page: AppPage): String = write(page)

  /** History state in Waypoint's format, `{waypoint: {index, page}}`, for tests that write it
    * themselves. Built by hand, not with `HistoryCodec`, so that the tests check the format.
    *
    * @param navigationIndex an Int, or `null` for an entry where the router does not know the index
    * @param pageStr serialized page, or `null` for an entry with only the index
    */
  protected def ourState(navigationIndex: js.Any, pageStr: String): js.Object = {
    js.Dynamic.literal(waypoint = js.Dynamic.literal(index = navigationIndex, page = pageStr))
  }

  /** JSON of [[ourState]] with only the index, e.g. what the router saves in a hash change entry
    * when it arrives, or when a page fails to encode.
    */
  protected def indexOnlyStateJson(navigationIndex: js.Any): String = {
    js.JSON.stringify(ourState(navigationIndex, pageStr = null))
  }

  protected def makeRouter(
    preventNavigation: NavigationEvent[AppPage] => EventStream[Boolean] = _ => EventStream.fromValue(false),
    routeFallback: String => AppPage = url => throw new Exception(s"Test router has no route for URL: $url"),
    initialRelativeUrl: String = "/app/library/700",
    owner: Owner = testOwner,
    codecSerializePage: AppPage => String = serializePage,
    getPageTitle: AppPage => String = _.toString,
    reconcileInitialPage: (AppPage, AppPage) => AppPage = Router.useSavedPage
  ): Router[AppPage] = {
    // Establish a known starting URL. `pushState` also drops any forward entries left over from
    // a previous test, so every test starts at the end of the session history, where
    // `history.back()` is available and `history.forward()` is not.
    // `null` state, like a real page load. The router then saves its own state in this entry.
    dom.window.history.pushState(null, "", initialRelativeUrl)

    routerOnCurrentEntry(preventNavigation, routeFallback, owner, codecSerializePage, getPageTitle, reconcileInitialPage)
  }

  /** Simulates a page reload: creates a router on the current history entry, without pushing a
    * new entry first like [[makeRouter]] does. So, the new router starts on an entry that already
    * has our state, as it does after a real reload.
    *
    * Note: You must kill the previous router's owner first,
    * otherwise both routers will handle popstate events.
    *
    * We can't do a real reload in tests: the test runner itself runs in this page, and a reload
    * would kill it mid-run. So this is a mock, and it only covers part of what a reload does.
    *
    * What it gets right, because it uses the real browser history:
    *  - The current entry keeps its URL and `history.state`, and so do the entries around it.
    *    Browsers keep both across a reload.
    *  - The new router reads them on start, as the app's router would on page load.
    *  - The old router stops handling popstate events (once its owner is killed), as if its page
    *    was gone.
    *
    * What it does not test:
    *  - That after a real reload, Back / Forward to the entries the old page pushed fire popstate
    *    in the reloaded page, instead of loading a new page. Waypoint's index handling depends on
    *    this. It was checked by hand in Chromium only, not in Firefox or Safari.
    *  - A fresh JS environment. Everything global survives here: `document.title`, window event
    *    listeners, Airstream error callbacks, the test's history spies. `Router` keeps no global
    *    state, so a new `Router` instance is a fresh start for Waypoint itself.
    *  - What the old page does as it unloads (`beforeunload`, `pagehide`). E.g. a real reload
    *    while a browser navigation waits for the guard loads the entry the browser is on, and the
    *    pending navigation is lost. Killing the old owner only approximates that.
    *  - Anything the server does on reload, e.g. redirecting to another URL.
    */
  protected def reloadRouter(
    preventNavigation: NavigationEvent[AppPage] => EventStream[Boolean] = _ => EventStream.fromValue(false),
    routeFallback: String => AppPage = url => throw new Exception(s"Test router has no route for URL: $url"),
    owner: Owner = testOwner,
    reconcileInitialPage: (AppPage, AppPage) => AppPage = Router.useSavedPage
  ): Router[AppPage] = {
    routerOnCurrentEntry(preventNavigation, routeFallback, owner, serializePage, _.toString, reconcileInitialPage)
  }

  private def routerOnCurrentEntry(
    preventNavigation: NavigationEvent[AppPage] => EventStream[Boolean],
    routeFallback: String => AppPage,
    owner: Owner,
    codecSerializePage: AppPage => String,
    getPageTitle: AppPage => String,
    reconcileInitialPage: (AppPage, AppPage) => AppPage
  ): Router[AppPage] = {
    val codec = new HistoryCodec[AppPage](
      serializePage = codecSerializePage,
      deserializePage = pageStr => read[AppPage](pageStr),
    )

    new Router[AppPage](
      routes = routes,
      codec = codec,
      getPageTitle = getPageTitle,
      routeFallback = routeFallback,
      preventNavigation = preventNavigation,
      reconcileInitialPage = reconcileInitialPage,
      owner = owner
    )
  }

  /** Asserts the router's entire observable state at once: the page it renders, the URL the user
    * sees, and the navigation index and page that it saved in the current history entry.
    *
    * Tests assert all of it after every step, so that a navigation which only half happened —
    * page updated but URL not, or URL updated but the index left behind — can not pass.
    */
  protected def expectCurrent(
    router: Router[AppPage],
    page: AppPage,
    relativeUrl: String,
    navigationIndex: js.Any
  )(implicit
    pos: scalactic.source.Position
  ): Assertion = {
    router.currentPageSignal.now() shouldBe page
    dom.window.location.href shouldBe (origin + relativeUrl)
    HistoryProbe.stateJson shouldBe js.JSON.stringify(ourState(navigationIndex, serializePage(page)))
  }
}
