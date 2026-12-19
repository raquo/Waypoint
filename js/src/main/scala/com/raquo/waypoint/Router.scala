package com.raquo.waypoint

import com.raquo.laminar.api.L._
import com.raquo.waypoint.navigation.{CommittedEntry, NavigationKind, NavigationRequest, PendingNavigation}
import org.scalajs.dom

import scala.util.{Failure, Success, Try}

/**
  * @param routes              - List of routes that this router can handle. You should only have one router for your
  *                              app, so put all your routes here. There is no concept of subrouters, this is achieved
  *                              by a combination of Page type hierarchy and nested rendering signals using the patterns
  *                              described in README.
  *                              If none of the routes match the provided URL upon initial page load,
  *                              [[routeFallback]] will be used instead.
  *
  * @param routeFallback       - receives a URL that none of the routes match, and returns a page to render for it.
  *                              Used on initial page load, and when the user goes to a history entry whose state
  *                              has no page we can decode (e.g. a `#fragment` change), and its URL matches no route.
  *                              When rendering a fallback page, the URL will stay the same.
  *                              Better return a "not found" page than throw: see "Failing to Match Routes" in
  *                              the README for what happens when this throws.
  *                              If you want to perform any logic (such as redirects) in case of this fallback,
  *                              put it in the renderer (whatever you have responding to router.currentPageSignal).
  *
  * @param popStateEvents      - typically windowEvents(_.onPopState) in Laminar
  *
  * @param preventNavigation   - optionally prevent a navigation, e.g. to show a "you have unsaved changes" dialog.
  *                              For each navigation this callback is invoked and returns an EventStream that should
  *                              emit one Boolean: `true` to prevent (block) the navigation, `false` to allow it.
  *                              If the stream never emits, the navigation stays pending (blocked) indefinitely.
  *                              If another navigation is requested while this stream is still pending, the new
  *                              navigation supersedes the pending one: the pending navigation is abandoned, this
  *                              stream is unsubscribed from (so that a guard which puts a confirmation dialog on
  *                              screen when started can take it down again when stopped), and the guard is asked
  *                              afresh about the new navigation. An answer that arrives from an abandoned stream
  *                              after that point is ignored.
  *                              Note that browser Back / Forward navigations and `#fragment` changes have already
  *                              happened by the time Waypoint learns about them (this is how the History API works),
  *                              so to prevent one, Waypoint sends the browser back to the history entry it came from.
  *                              Not called when the browser moves to a history entry without Waypoint's index (e.g.
  *                              saved by Waypoint v10.0.0-M7 or older), or when the app is on such an entry:
  *                              Waypoint couldn't undo that move.
  *
  * @param reconcileInitialPage - receives `(savedPage, urlPage)`, and returns the page to start on.
  *
  *                              Called on full page load* (e.g. reload, or Back to the app from another site)
  *                              (*assuming that the router is initialized on page load), but only IF the saved page
  *                              and the browser URL CAN be reconciled – i.e. if the history entry has a page saved
  *                              by Waypoint, with the same URL as the page from the current URL. Otherwise, Waypoint
  *                              starts on the page from the URL (or [[routeFallback]]).
  *
  *                              You can return either page, or merge them. In this callback, you can choose whether
  *                              to recover `savedPage` fields that are missing from the URL, such as scroll position.
  *
  *                              You must return a page with the same URL: Waypoint keeps the current URL.
  *                              If you return a page with a different URL, or throw, Waypoint reports the error, and
  *                              starts on the page from the URL, ignoring your return value.
  *
  *                              Default: [[Router.useSavedPage]] (recover full saved page state).
  *                              Prior to Waypoint v10.0.0, the default was [[Router.useUrlPage]] (ignore saved page state).
  *
  * @param owner               - typically unsafeWindowOwner in Laminar (if the router should never die, i.e. it's a whole app router)
  *
  * @param origin              - e.g. "http://localhost:8080", without trailing slash
  *
  * @param currentUrl          - typically isInitial => dom.window.location.href, but you may want to override this
  *                              for testing or to virtually clean the URLs that Waypoint sees if something else is
  *                              messing with your URLs (e.g. Keycloak-JS adding malformed query params)
  *
  * @throws Exception          - when the initial [[currentUrl]] is not absolute or does not match [[origin]]
  */
class Router[BasePage](
  routes: List[Route[? <: BasePage, ?]],
  codec: HistoryCodec[BasePage],
  getPageTitle: BasePage => String,
  routeFallback: String => BasePage = Router.throwOnUnknownUrl,
  popStateEvents: EventStream[dom.PopStateEvent] = windowEvents(_.onPopState),
  preventNavigation: NavigationEvent[BasePage] => EventStream[Boolean] = (_: NavigationEvent[BasePage]) => EventStream.fromValue(false),
  reconcileInitialPage: (BasePage, BasePage) => BasePage = Router.useSavedPage[BasePage],
  protected val owner: Owner = unsafeWindowOwner,
  val origin: String = Router.canonicalDocumentOrigin,
  currentUrl: => String = dom.window.location.href
) extends Router.All[BasePage] {

  /** The history entry the app is on, i.e. the entry whose page the app shows.
    *
    * This changes only when a navigation commits. The browser moves before we hear about it, and
    * we may undo that move, so while a navigation is pending or being undone, the browser is on
    * another entry ([[browserIndexOpt]]). [[restoreCommittedEntry]] brings it back here.
    *
    * `None` only until the initial page load sets it, or if that failed early (e.g. the URL does
    * not match `origin`).
    */
  private var committedEntryOpt: Option[CommittedEntry[BasePage]] = None

  /** History index of the entry the app is on.
    *
    * We save an index in every history entry we write. On `popState`, we compare the entry's
    * index with this one to tell Back from Forward. The URL can't tell: two adjacent entries can
    * have the same URL.
    *
    * `None` if the app's entry has no index of ours, e.g. a page saved by Waypoint v10.0.0-M7 or
    * older. Then we can't tell Back from Forward when the browser moves onto or off this entry,
    * so we couldn't undo such a move. So we don't ask `preventNavigation` about it, and allow it.
    */
  private def committedIndexOpt: Option[Int] = committedEntryOpt.flatMap(_.indexOpt)

  /** True if the browser deleted the app's entry, so [[restoreCommittedEntry]] can't go back to
    * it. That happens if the browser adds a hash change entry while it's behind the app's entry,
    * e.g. the user clicks an `#anchor` while a Back is pending: the browser deletes every entry
    * after the one it's on. Cleared when a navigation commits.
    *
    * While it's true, no entry is the app's entry, even one with the app's index: if the browser
    * was one entry behind the app's entry, the hash change entry takes the app's index.
    */
  private var appEntryIsGone: Boolean = false

  /** History index of the entry the browser is on. It's not the app's entry
    * ([[committedIndexOpt]]) while the guard decides about a Back / Forward, until our undo of a
    * prevented one lands, and if we have no page for the entry the browser moved to (see
    * [[handlePopState]]).
    *
    * We keep track of it, rather than read it from `history.state`, because of hash changes. A
    * new hash change entry has no state of ours, and its index is one more than the index of the
    * entry the browser was on before, which only we remember. (We save its index in it as soon
    * as we see it, see [[handlePopState]].)
    *
    * During a `popState`, `history.state` is always the event's entry, even in a burst of quick
    * Back / Forward presses: the browser applies the next one only after our handler returns
    * (see `HistoryEventsSpec`).
    *
    * `None` if the browser's entry has no index of ours.
    */
  private var browserIndexOpt: Option[Int] = None

  /** True from when we call `history.go` to undo a move (see [[restoreCommittedEntry]]), until
    * the next `popState`.
    *
    * While it's true:
    *  - We don't send another undo. [[browserIndexOpt]] still says the browser is away from the
    *    app's entry, but the undo on its way will take it there.
    *  - We don't write to the history. A push / replace that the guard allows waits for our undo
    *    to land (see [[resolveNavigation]]). Otherwise a replace would write the entry the
    *    browser is leaving, and a push would cancel our undo, and go after that entry (see
    *    `HistoryEventsSpec`).
    *
    * We don't use this flag to recognize our undo's `popState`: the user can press Back / Forward
    * before our undo lands, and the browser can merge both moves into one `popState`. Instead,
    * [[handlePopState]] checks which entry the browser landed on.
    */
  private var undoInFlight: Boolean = false

  /** The navigation that waits for `preventNavigation` to answer (or, if allowed, for our undo
    * to land, see [[resolveNavigation]]). A newer navigation supersedes it. Once a navigation is
    * not in here, we ignore its guard's answer.
    */
  private var pendingNavigationOpt: Option[PendingNavigation[BasePage]] = None

  /** You can force the router to emit a page using `forcePage`.
    * This will not update the URL or create/update a history record.
    * But this will update the document title (unless the page's title is empty)
    */
  private val forcePageBus = new EventBus[BasePage]

  private val pageBus = new EventBus[BasePage]

  /** Note: this can be in an errored state if:
    *  - initial [[currentUrl]] does not match [[origin]]
    *  - [[routeFallback]] was invoked and threw an Exception
    */
  val currentPageSignal: StrictSignal[BasePage] = {
    val forcedPage = forcePageBus.events.map { page =>
      pageTitleOpt(page).filter(_.nonEmpty).foreach(replacePageTitle)
      page
    }

    val initialUrl: String = currentUrl
    lazy val initialPage = {
      if (!Utils.absoluteUrlMatchesOrigin(origin, url = initialUrl)) {
        throw new WaypointException(s"Initial URL does not belong to origin: $initialUrl vs $origin/ - Use the full absolute URL for initialUrl, and don't include the trailing slash in origin")
      }

      val initialRelativeUrl = Utils.makeRelativeUrl(origin, initialUrl)

      // After a reload, or coming back from another site, the entry already has our index. We
      // keep it, because the entries around it have indexes relative to it.
      // Null state means a new entry, so we start counting from 0.
      // Other state without our index (e.g. from Waypoint v10.0.0-M7 or older) gives `None`.
      val initialState = dom.window.history.state
      val initialIndexOpt = if (initialState == null) Some(0) else codec.decodeIndex(initialState)

      // If `routeFallback` threw, we have no page, but we still save the index.
      val initialPageTry = initialPageForUrl(initialUrl)
      val initialPageOpt = initialPageTry.toOption
      val initialPageTitleOpt = initialPageOpt.flatMap(pageTitleOpt)

      // We keep the current URL, not the page's URL, because the current URL might have query
      // params that the page does not have.
      val initialEntry = CommittedEntry(
        indexOpt = initialIndexOpt,
        pageOpt = initialPageOpt,
        relativeUrl = initialRelativeUrl,
        pageTitleOpt = initialPageTitleOpt
      )

      setCommittedEntry(initialEntry)

      // Save our index in this entry, and the page if we have one. Without our state, going Back
      // to this entry would look like a new hash change entry, i.e. a step forward.
      // If `replaceState` throws, the browser is still on this entry, so we still start on this
      // page. The entry keeps its old state. If that's null, our next push saves our index in it
      // (see `writeAppEntry`).
      writeAppEntry(initialEntry, push = false)
      initialPageTitleOpt.foreach(replacePageTitle)

      initialPageTry
    }

    EventStream
      .merge(pageBus.events, forcedPage)
      .startWithTry(initialPage)
      .observe(using owner)
  }

  // --

  // A navigation that replaces a pending one lets `NavigationPrompt` go from the old request
  // straight to the new one, see `NavigationPrompt.deferClosesWhile`.
  popStateEvents.foreach { ev =>
    NavigationPrompt.deferClosesWhile(handlePopState(ev))
  }(using owner)

  // --

  /** @throws Exception when url is malformed */
  def pageForAbsoluteUrl(url: String): Option[BasePage] = {
    if (Utils.absoluteUrlMatchesOrigin(origin, url = url)) {
      val relativeUrl = url.substring(origin.length)
      pageForRelativeUrl(relativeUrl)
    } else if (url == origin) {
      // Special case to make this case work
      pageForRelativeUrl("/")
    } else {
      None
    }
  }

  /** @throws Exception when url is not relative or is malformed */
  def pageForRelativeUrl(url: String): Option[BasePage] = {
    if (!Utils.isRelative(url)) {
      throw new WaypointException("Relative URL must be relative to the origin, i.e. it must start with /, whereas `$url` was given.")
    }
    var page: Option[BasePage] = None
    routes.exists { route =>
      page = route.pageForRelativeUrl(origin, url)
      page.isDefined
    }
    page
  }

  /** Note: This does not consider fallback pages unless you provided routes for them.
    *
    * @throws Exception when matching route is not found in router.
    */
  def absoluteUrlForPage(page: BasePage): String = {
    origin + relativeUrlForPage(page)
  }

  /** Note: This does not consider fallback pages unless you provided routes for them.
    *
    * @throws Exception when matching route is not found in router.
    */
  def relativeUrlForPage(page: BasePage): String = {
    var url: Option[String] = None
    routes.exists { route =>
      url = route.relativeUrlForPage(page)
      url.isDefined
    }
    url.getOrElse(throw new WaypointException(s"Router has no route for this page: $page"))
  }

  // @TODO[Naming] Rename {push,replace}State to {push,replace}Page?
  //  - Follows History API naming now
  //  - But forcePage can't be forceState, since that doesn't actually touch history state
  //  - Maybe it's for the better the way it is...

  /** Pushes state by creating a new history record.
    *
    * This is the standard method to call to navigate to another page.
    *
    * [[https://developer.mozilla.org/en-US/docs/Web/API/History/pushState pushState @ MDN]]
    * [[https://developer.mozilla.org/en-US/docs/Web/API/History_API History API @ MDN]]
    */
  def pushState(page: BasePage): Unit = {
    Try(
      NavigationPrompt.deferClosesWhile(
        submitNavigation(navigationRequestFromPage(page, replace = false))
      )
    ) match {
      case Success(_) => ()
      case Failure(err) => AirstreamError.sendUnhandledError(err)
    }
  }

  /** Replaces state without creating a new history record.
    *
    * Call this when you want to "erase" the current page from history, replacing it with the new page.
    * For example, you may want to replace the login page with the home page after a successful log in,
    * so that if the user goes "back", they skip over the login page to go back further to the previous page.
    *
    * [[https://developer.mozilla.org/en-US/docs/Web/API/History/replaceState replaceState @ MDN]]
    * [[https://developer.mozilla.org/en-US/docs/Web/API/History_API History API @ MDN]]
    */
  def replaceState(page: BasePage): Unit = {
    Try(
      NavigationPrompt.deferClosesWhile(
        submitNavigation(navigationRequestFromPage(page, replace = true))
      )
    ) match {
      case Success(_) => ()
      case Failure(err) => AirstreamError.sendUnhandledError(err)
    }
  }

  /** Replaces just the document title (and updates the current history record with it).
    *
    * If your `Page` type does not have enough information in it to set a
    * meaningful document title, for example because you need to asynchronously
    * fetch data containing the name/title from the backend, then you can call
    * this method to update the document title once you know what it should be.
    *
    * This will work like [[replaceState]], except it will only update the title
    * in the current history record, keeping the URL and other state data intact.
    */
  def replacePageTitle(title: String): Unit = {
    dom.document.title = title
  }

  /** Forces router.currentPageSignal to emit this page without updating the URL or touching the history records.
    *
    * Use this to display a full screen "not found" page when the route matched but is invalid
    * for example because /user/123 refers to a non-existing user, something that you can't
    * know during route matching.
    *
    * Note, this will update dom.document.title unless the provided page's title is empty.
    * This will update the title of the current record in the history API.
    */
  def forcePage(page: BasePage): Unit = {
    forcePageBus.emit(page)
  }

  /** This returns a Laminar modifier that should be used like this:
    *
    * {{{
    * a(router.navigateTo(libraryPage), "Library")
    * button(router.navigateTo(logoutPage), "Log out")
    * }}}
    *
    * When the element is clicked, it triggers Waypoint navigation to the provided page.
    *
    * When used with `a` link elements:
    *  - This modifier also sets the `href` attribute to the page's absolute URL
    *  - This modifier ignores clicks when the user is holding a modifier key like Ctrl/Shift/etc. while clicking
    *    - In that case, the browser's default link action (e.g. open in new tab) will happen instead
    */
  def navigateTo(
    page: BasePage,
    replaceState: Boolean = false
  ): Binder[Element] = Binder { el =>
    // #TODO[Airstream/Laminar] We should not need two redundant implementations of navigateTo (but we want to optimize performance)
    //  - We should work on StaticSource type, and perhaps add `mapSource` method on Source for some simple transforms?
    // #TODO[API] What about custom elements / web components? Do we need special handling for them?
    val isLinkElement = el.ref.isInstanceOf[dom.html.Anchor]

    if (isLinkElement) {
      Try(absoluteUrlForPage(page)) match {
        case Success(url) => href(url)(el.asInstanceOf[HtmlElement])
        case Failure(err) => AirstreamError.sendUnhandledError(err)
      }
    }

    // If element is a link, AND user was holding a modifier key while clicking:
    //  - Do nothing, browser will open the URL in new tab / window / etc. depending on the modifier key
    // Otherwise:
    //  - Perform regular pushState/replaceState transition

    val onRegularClick = onClick
      .filter(ev => !(isLinkElement && (ev.ctrlKey || ev.metaKey || ev.shiftKey || ev.altKey)))
      .preventDefault

    (onRegularClick --> { _ =>
      if (replaceState) {
        this.replaceState(page)
      } else {
        pushState(page)
      }
    }).bind(el)
  }

  /** This is similar to the other [[navigateTo]] method, except it takes a Signal[Page] rather than just Page.
    *
    * This returns a Laminar modifier that should be used like this:
    *
    * {{{
    * val signalOfPage: Signal[Page] = ???
    * a(
    *   router.navigateTo(signalOfPage),
    *   "Go to page"
    * )
    * button(
    *   router.navigateTo(signalOfPage),
    *   signalOfPage.map(_.pageName)
    * )
    * }}}
    *
    * When the element is clicked, it triggers Waypoint navigation to the provided page.
    *
    * When used with `a` link elements:
    *  - This modifier also sets the `href` attribute to the page's absolute URL
    *  - This modifier ignores clicks when the user is holding a modifier key like Ctrl/Shift/etc. while clicking
    *    - In that case, the browser's default link action (e.g. open in new tab) will happen instead
    */
  def navigateTo(
    pageSignal: Signal[BasePage],
    replaceState: Boolean
  ): Binder[Element] = Binder { el =>
    // #TODO[API] What about custom elements / web components? Do we need special handling for them?
    val isLinkElement = el.ref.isInstanceOf[dom.html.Anchor]

    if (isLinkElement) {
      (pageSignal --> { page =>
        Try(absoluteUrlForPage(page)) match {
          case Success(url) =>
            href(url)(el.asInstanceOf[HtmlElement])
          case Failure(err) =>
            AirstreamError.sendUnhandledError(err)
        }
      }).bind(el)
    }

    // If element is a link, AND user was holding a modifier key while clicking:
    //  - Do nothing, browser will open the URL in new tab / window / etc. depending on the modifier key
    // Otherwise:
    //  - Perform regular pushState/replaceState transition

    val onRegularClick = onClick
      .filter(ev => !(isLinkElement && (ev.ctrlKey || ev.metaKey || ev.shiftKey || ev.altKey)))
      .preventDefault

    (onRegularClick(_.sample(pageSignal)) --> { page =>
      if (replaceState) {
        this.replaceState(page)
      } else {
        pushState(page)
      }
    }).bind(el)
  }

  // #TODO[API,Laminar,Airstream] We can't have multiple overloads with default args.
  //  Need to use a single SignalSource for a single, efficient, implementation for all of those.
  /** Version of `navigateTo(pageSignal)` with `replaceState = false (the default)` */
  def navigateTo(
    pageSignal: Signal[BasePage]
  ): Binder[Element] = {
    navigateTo(pageSignal, replaceState = false)
  }

  // --

  /** The page's title, or None if `getPageTitle` throws. The title is not important enough
    * to stop a navigation, so in that case we report the error and keep the current title.
    */
  private def pageTitleOpt(page: BasePage): Option[String] = {
    Try(getPageTitle(page)) match {
      case Success(title) =>
        Some(title)
      case Failure(err) =>
        AirstreamError.sendUnhandledError(err)
        None
    }
  }

  private def navigationRequestFromPage(
    page: BasePage,
    replace: Boolean
  ): NavigationRequest[BasePage] = {
    new NavigationRequest[BasePage](
      page = page,
      kind = if (replace) NavigationKind.Replace else NavigationKind.Push,
      relativeUrl = relativeUrlForPage(page)
    )
  }

  /** Handles the window's popstate event. The browser fires it:
    * - when the user goes Back / Forward
    * - when the user changes the URL's `#fragment` (e.g. clicks a `#link`, or edits the URL)
    * - when we undo a prevented navigation with `history.go`
    * but not on initial page load, or when we call `pushState` / `replaceState`.
    */
  private def handlePopState(ev: dom.PopStateEvent): Unit = {
    // The browser has already moved, so `ev.state` and the URL describe where it now is.
    val entryIndexOpt = codec.decodeIndex(ev.state)

    undoInFlight = false

    // If the browser is back on the app's entry, this is not a navigation, so we don't ask the
    // guard. E.g. our undo landed, or the user pressed Back while a navigation was pending, then
    // Forward.
    // If the browser deleted the app's entry, no entry is the app's entry, even if it has the
    // app's index: a hash change entry can take it (see `appEntryIsGone`).
    if (!appEntryIsGone && entryIndexOpt.exists(committedIndexOpt.contains)) {
      browserIndexOpt = committedIndexOpt
      // A pending Back / Forward / hash change was about an entry that the browser has left, so
      // we cancel it. A pending push / replace is still valid, so we keep it. If the guard has
      // already allowed it, it was waiting for our undo to land, so we commit it now.
      pendingNavigationOpt.foreach { pending =>
        pending.request.kind match {
          case _: NavigationKind.BrowserInitiated =>
            supersede(pending)
          case _: NavigationKind.RouterInitiated =>
            if (pending.isAllowed) {
              pendingNavigationOpt = None
              commitNavigation(pending.request)
            }
        }
      }
      return
    }

    // Like any new navigation, this one cancels a pending navigation.
    pendingNavigationOpt.foreach(supersede)

    val url = currentUrl
    val relativeUrl = Utils.makeRelativeUrl(origin, url)

    // Null state means a new entry that the browser added for a hash change, right after the
    // entry it was on. We save our state in every other entry, and in this one too, right away
    // (see `saveHashChangeIndex` below).
    // https://stackoverflow.com/a/33169145/2601788
    val isHashChange = ev.state == null

    // A hash change entry comes right after the entry the browser was on, which is not the
    // app's entry if a Back / Forward is pending.
    val destinationIndexOpt = if (isHashChange) browserIndexOpt.map(_ + 1) else entryIndexOpt

    // An undo goes from the destination to the app's entry. If either has no index of ours, we
    // couldn't undo this move, so we allow it without asking the guard, see `committedIndexOpt`.
    // Where the browser came from doesn't matter.
    val isUnguarded = committedIndexOpt.isEmpty || destinationIndexOpt.isEmpty

    // A hash change entry replaces every entry after the browser's entry. If the browser was
    // behind the app's entry (a Back is pending), the app's entry is gone now.
    if (isHashChange && committedIndexOpt.exists(committedIndex => browserIndexOpt.exists(_ < committedIndex))) {
      appEntryIsGone = true
    }

    // The browser is there now, whatever we decide next.
    browserIndexOpt = destinationIndexOpt

    // The guard is asked about a move away from the app's entry, so we compare with its index.
    // If an index is unknown, the kind does not matter, since we don't ask the guard.
    val kind = {
      if (isHashChange) {
        NavigationKind.HashChange
      } else {
        (committedIndexOpt, destinationIndexOpt) match {
          case (Some(originIndex), Some(destinationIndex)) if destinationIndex < originIndex =>
            NavigationKind.Back
          case _ =>
            NavigationKind.Forward
        }
      }
    }

    // For entries whose state does not give us a page. Note: `routeFallback` can throw.
    def pageFromUrl(): BasePage =
      pageForAbsoluteUrl(url)
        .getOrElse(routeFallback(url))

    val requestTry = Try {
      val maybePageTry = codec.decodePage(ev.state)

      // If the state has a page that we can't decode (e.g. a new version of the app changed how
      // pages are serialized), we report it. When committed, we save the page again (see
      // `commitNavigation`), so that this error does not repeat next time.
      maybePageTry.foreach(_.failed.foreach(AirstreamError.sendUnhandledError))

      // If the state has no page, or we can't decode it, we get the page from the URL.
      val destinationPage = maybePageTry.flatMap(_.toOption).getOrElse(pageFromUrl())

      new NavigationRequest[BasePage](
        page = destinationPage,
        kind = kind,
        relativeUrl = relativeUrl
      )
    }

    // A new hash change entry has no state of ours. Unless we commit it right away, we save its
    // index in it now, while the browser is on it. Otherwise, if the navigation is then
    // superseded or prevented, or has no page, the entry keeps null state, and a later visit
    // from anywhere but the entry before it would get the wrong index (see
    // `destinationIndexOpt`).
    // The guard answers after this method returns, even a guard that answers at once (we're in
    // an Airstream transaction), so if it allows the navigation, the commit writes the entry
    // again. If `replaceState` throws, both writes report the error.
    def saveHashChangeIndex(): Unit = {
      if (isHashChange) {
        Try(saveIndexWithoutPage(destinationIndexOpt))
          .failed.foreach(AirstreamError.sendUnhandledError)
      }
    }

    requestTry match {
      case Success(request) if isUnguarded =>
        commitNavigation(request)
      case Success(request) =>
        saveHashChangeIndex()
        submitNavigation(request)
      case Failure(err) =>
        saveHashChangeIndex()
        // We have no page for this entry (`routeFallback` threw), so the app stays on its page,
        // and the browser stays on this entry. We don't undo the move: with the default
        // `routeFallback`, which throws, the user could then never go Back past an old URL that
        // no longer matches a route.
        AirstreamError.sendUnhandledError(err)
    }
  }

  private def submitNavigation(request: NavigationRequest[BasePage]): Unit = {
    // The last navigation wins: it supersedes a pending one. Like Vue Router and Angular, and
    // so that whatever the user does while a guard's dialog is open (Back, a link) takes over.
    pendingNavigationOpt.foreach(supersede)

    val pending = new PendingNavigation(request)
    pendingNavigationOpt = Some(pending)

    currentPageSignal.tryNow() match {
      case Success(fromPage) =>
        askPreventNavigation(pending, fromPage)
      case Failure(_) =>
        // The app has no page, because the initial load failed (e.g. `routeFallback` threw).
        // There's nothing to leave, so we don't call `preventNavigation`, and allow the navigation.
        resolveNavigation(pending, prevent = false)
    }
  }

  private def askPreventNavigation(pending: PendingNavigation[BasePage], fromPage: BasePage): Unit = {
    val request = pending.request
    val nav = NavigationEvent[BasePage](
      fromPage = fromPage,
      toPage = request.page,
      kind = request.kind,
      toRelativeUrl = request.relativeUrl
    )

    Try(preventNavigation(nav)) match {
      case Success(stream) =>
        val subscription = stream
          // Like a guard that throws (see below), we report the error and allow the navigation.
          // Otherwise the navigation would stay pending forever.
          .recover[Boolean] { case err =>
            AirstreamError.sendUnhandledError(err)
            Some(false) // fail open
          }
          .take(1)
          .foreach(prevent => resolveNavigation(pending, prevent))(using owner)
        // If the guard already answered (a sync guard outside of an Airstream transaction), or
        // the navigation was superseded, this kills the subscription right away.
        pending.holdGuard(subscription)
      case Failure(err) =>
        AirstreamError.sendUnhandledError(err)
        resolveNavigation(pending, prevent = false) // fail open
    }
  }

  /** The page to start on, when the router is created.
    *
    * If the current entry has a saved page with the same URL as the page that we get from
    * `initialUrl`, we let `reconcileInitialPage` choose between them. By default it returns the
    * saved page, as on Back / Forward. E.g. on reload, this keeps data that's in the page, but not
    * in the URL.
    * Otherwise, we use the page from the URL.
    *
    * We compare the URLs that our routes make for both pages, not the current URL. The current
    * URL can have query params that the page doesn't have, and the saved page should still match.
    * Neither side comes from the browser, so it doesn't matter that the browser can change URLs.
    *
    * If the URLs are different (e.g. other code changed the URL, but kept our state), the URL
    * wins, because it's what the user sees. If the saved page fails to decode, we report it.
    *
    * If the URL matches no route, we call `routeFallback`, and return its error if it throws.
    */
  private def initialPageForUrl(initialUrl: String): Try[BasePage] = {
    pageForAbsoluteUrl(initialUrl) match {
      case Some(urlPage) =>
        codec.decodePage(dom.window.history.state) match {
          case Some(Success(savedPage)) =>
            val urlPageUrl = relativeUrlForPage(urlPage)
            // `relativeUrlForPage` throws if the saved page has no route, then it doesn't match.
            val sameUrl = Try(relativeUrlForPage(savedPage) == urlPageUrl)
            if (sameUrl.getOrElse(false)) {
              Try(reconcileInitialPage(savedPage, urlPage)).flatMap(checkSameUrl(_, urlPageUrl)) match {
                case Success(page) =>
                  Success(page)
                case Failure(err) =>
                  AirstreamError.sendUnhandledError(err)
                  Success(urlPage)
              }
            } else {
              Success(urlPage)
            }
          case Some(Failure(err)) =>
            AirstreamError.sendUnhandledError(err)
            Success(urlPage)
          case None =>
            Success(urlPage)
        }
      case None =>
        Try(routeFallback(initialUrl))
    }
  }

  /** Returns `page` if its URL is `expectedUrl`, otherwise an error. For [[reconcileInitialPage]],
    * which must not change the URL: Waypoint keeps the current URL, so a page with another URL
    * would not match the URL that the user sees.
    */
  private def checkSameUrl(page: BasePage, expectedUrl: String): Try[BasePage] = {
    Try(relativeUrlForPage(page)) match {
      case Success(url) if url == expectedUrl =>
        Success(page)
      case Success(url) =>
        Failure(new WaypointException(
          s"reconcileInitialPage must return a page with the URL `$expectedUrl`, but it returned $page, with the URL `$url`. Using the page from the URL instead."
        ))
      case Failure(_) =>
        Failure(new WaypointException(
          s"reconcileInitialPage must return a page with the URL `$expectedUrl`, but it returned $page, which has no route. Using the page from the URL instead."
        ))
    }
  }

  /** Drops a pending navigation, because a newer one replaces it. We ignore its guard's answer.
    *
    * We don't undo anything here. A push / replace has not touched the history yet. If a
    * Back / Forward left the browser away from the app's entry, the newer navigation deals with
    * that: it commits from where the browser is (see [[commitNavigation]]), or, if prevented,
    * brings the browser back (see [[restoreCommittedEntry]]).
    */
  private def supersede(pending: PendingNavigation[BasePage]): Unit = {
    pendingNavigationOpt = None
    pending.killGuard()
  }

  private def resolveNavigation(pending: PendingNavigation[BasePage], prevent: Boolean): Unit = {
    // Should always be true: we take only one answer, and we kill the guard of a navigation
    // that we drop. This is a safety net.
    if (pendingNavigationOpt.contains(pending)) {
      pending.killGuard()
      if (prevent) {
        pendingNavigationOpt = None
        restoreCommittedEntry()
      } else if (undoInFlight) {
        // We don't write to the history until our undo lands (see `undoInFlight`). This
        // navigation stays pending, and `handlePopState` commits it then. Only a push / replace
        // can be pending here, because any `popState` ends `undoInFlight`.
        pending.allow()
      } else {
        pendingNavigationOpt = None
        commitNavigation(pending.request)
      }
    }
  }

  /** Our history state for this page. If `serializePage` throws, we report the error, and save
    * only the index. That's enough to tell Back from Forward when the user returns to this
    * entry, and the page will then come from the entry's URL.
    */
  private def encodeEntryState(
    indexOpt: Option[Int],
    pageOpt: Option[BasePage]
  ): HistoryCodec.State = {
    pageOpt match {
      case Some(page) =>
        Try(codec.encodeState(indexOpt, page)) match {
          case Success(state) =>
            state
          case Failure(err) =>
            AirstreamError.sendUnhandledError(err)
            codec.encodeWithoutPage(indexOpt)
        }
      case None =>
        codec.encodeWithoutPage(indexOpt)
    }
  }

  private def commitNavigation(request: NavigationRequest[BasePage]): Unit = {
    // Close the dialogs of the navigations that this one replaced before the new page renders.
    NavigationPrompt.closeDeferred()

    // The index of the entry that we write. We count from the entry the browser is on. That's
    // not the app's entry if this push / replace superseded a pending Back / Forward. We read
    // `browserIndexOpt` now, not when the navigation was requested, because our undo can land
    // in between. For a Back / Forward / hash change, `handlePopState` has set it to the entry
    // that the browser moved to.
    // If the browser's entry has no index of ours (e.g. a page saved by Waypoint v10.0.0-M7 or
    // older), we save `index: null` in it, and a push starts counting from 0. Any number works
    // there: the entries before it have no index either, and `pushState` drops the ones after.
    val destinationIndexOpt = request.kind match {
      case NavigationKind.Push => Some(browserIndexOpt.fold(0)(_ + 1))
      case NavigationKind.Replace | NavigationKind.Back | NavigationKind.Forward | NavigationKind.HashChange => browserIndexOpt
    }

    // Only now, so that we don't report a failing `getPageTitle` for prevented navigations.
    val pageTitleOpt = this.pageTitleOpt(request.page)

    val entry = CommittedEntry(
      indexOpt = destinationIndexOpt,
      pageOpt = Some(request.page),
      relativeUrl = request.relativeUrl,
      pageTitleOpt = pageTitleOpt
    )

    // Every navigation saves its page in its history entry, so that the history always has
    // what the app showed, in the current format.
    // For Back / Forward / hash change, the browser is already on this entry. We save our state
    // in it, so that a new hash change entry gets our index, an entry saved by Waypoint
    // v10.0.0-M7 or older gets the current format, and a page that we could not decode doesn't
    // fail again.
    val isWritten = writeAppEntry(
      entry = entry,
      push = request.kind == NavigationKind.Push
    )

    // We update our state only after writing the history, so that if that throws, our state
    // still matches the browser's.
    val browserIsThere = request.kind match {
      case _: NavigationKind.BrowserInitiated =>
        true // Even if we could not write our state.
      case _: NavigationKind.RouterInitiated =>
        isWritten
    }
    if (browserIsThere) {
      setCommittedEntry(entry)
      pageTitleOpt.foreach(replacePageTitle)
      pageBus.emit(request.page)
    } else {
      // As if the guard prevented this push / replace: if it superseded a pending Back /
      // Forward, the browser is not on the app's entry, so we bring it back.
      restoreCommittedEntry()
    }
  }

  /** Writes the app's entry (its state, URL and title) into the history: a new entry with
    * `pushState`, or the entry the browser is on with `replaceState`. Keeps the document title
    * if the entry has no page title.
    *
    * `pushState` / `replaceState` can throw, e.g. Safari throws after 100 calls in 10 seconds,
    * and browsers can throw if the state is too large. Then we report the error, and return
    * false. The caller decides whether the entry is still the app's entry.
    */
  private def writeAppEntry(
    entry: CommittedEntry[BasePage],
    push: Boolean
  ): Boolean = {
    val writeTry = Try {
      val state = encodeEntryState(entry.indexOpt, entry.pageOpt)
      val title = entry.pageTitleOpt.getOrElse(dom.document.title)
      if (push) {
        // If saving our state in the entry the browser is on failed, it may still have null
        // state: a hash change entry whose index we could not save when it arrived (see
        // `handlePopState`), or the initial entry. We save its index, so that going Back to it
        // later is recognized as a Back. Otherwise it would look like a new hash change entry.
        if (dom.window.history.state == null) {
          saveIndexWithoutPage(browserIndexOpt)
        }
        dom.window.history.pushState(
          statedata = state,
          title = title,
          url = entry.relativeUrl
        )
      } else {
        dom.window.history.replaceState(
          statedata = state,
          title = title,
          url = entry.relativeUrl
        )
      }
    }
    writeTry.failed.foreach(AirstreamError.sendUnhandledError)
    writeTry.isSuccess
  }

  /** `history.replaceState` with only our index, keeping the entry's URL and the document title.
    * For an entry the browser is on that has no state of ours (a hash change entry).
    */
  private def saveIndexWithoutPage(indexOpt: Option[Int]): Unit = {
    dom.window.history.replaceState(
      statedata = codec.encodeWithoutPage(indexOpt),
      title = dom.document.title
    )
  }

  /** The app and the browser are now on this entry. */
  private def setCommittedEntry(entry: CommittedEntry[BasePage]): Unit = {
    committedEntryOpt = Some(entry)
    browserIndexOpt = entry.indexOpt
    appEntryIsGone = false
  }

  /** Brings the browser back to the app's entry, after a prevented navigation.
    *
    * We don't undo a specific navigation, we just go from where the browser is to the app's
    * entry. Usually the browser is on the app's entry after a prevented push / replace, so this
    * does nothing, unless that push / replace superseded a pending Back / Forward.
    *
    * We go the whole way in one `history.go`, not one entry at a time, which would ask the guard
    * about every entry on the way. The browser can be several entries away, e.g. if the user
    * picked an entry from the Back button's menu.
    *
    * If our undo is already on its way, we don't send another, see [[undoInFlight]].
    *
    * If the browser deleted the app's entry (see [[appEntryIsGone]]), there's nowhere to go.
    * Instead, we write the app's entry (its page, URL and title) into the entry the browser is
    * on, and that becomes the app's entry. The user stays on the app's page and URL, but the
    * deleted entries stay deleted.
    *
    * That entry isn't always the hash change entry. If a Back / Forward superseded the hash
    * change and is prevented, the browser is on that Back's entry, a real page, and we write over
    * it, so the user loses it, while the hash change entry stays after it (see SupersedeSpec).
    * We could undo onto the hash change entry and write there instead, but we chose not to (Dec
    * 2026): it needs three actions in a row while the guard is deciding, the only loss is one
    * entry in the history, and the undo would add a `history.go` that the browser can drop if
    * the user keeps pressing Back / Forward (see HistoryEventsSpec).
    */
  private def restoreCommittedEntry(): Unit = {
    NavigationPrompt.closeDeferred()

    if (appEntryIsGone) {
      // `appEntryIsGone` is only set when we have a committed entry.
      committedEntryOpt.foreach { entry =>
        // If `replaceState` throws, the entry keeps its URL, but we still make it the app's
        // entry, so that later undos go to an entry that exists.
        val restoredEntry = entry.copy(indexOpt = browserIndexOpt)
        writeAppEntry(restoredEntry, push = false)
        setCommittedEntry(restoredEntry)
      }
    } else if (!undoInFlight) {
      // If an index is unknown, we can't undo. Then the browser is usually on the app's entry
      // anyway, because we don't ask the guard about moves onto entries without our index, or
      // while the app is on one.
      for {
        committedIndex <- committedIndexOpt
        browserIndex <- browserIndexOpt
      } {
        val delta = committedIndex - browserIndex
        if (delta != 0) { // .go(0) would reload the document – avoid that.
          dom.window.history.go(delta)
          undoInFlight = true
        }
      }
    }
  }

}

object Router {

  /** The part of router that does not depend on the page type. */
  trait Shared {
    /** @see [[Router.replacePageTitle]] */
    def replacePageTitle(title: String): Unit

    /** @see [[Router.origin]] */
    val origin: String
  }

  /** The contravariant side of the router. */
  trait In[-BasePage] extends Shared {

    /** @see [[Router.absoluteUrlForPage]] */
    def absoluteUrlForPage(page: BasePage): String

    /** @see [[Router.relativeUrlForPage]] */
    def relativeUrlForPage(page: BasePage): String

    /** @see [[Router.pushState]] */
    def pushState(page: BasePage): Unit

    /** @see [[Router.replaceState]] */
    def replaceState(page: BasePage): Unit

    /** @see [[Router.forcePage]] */
    def forcePage(page: BasePage): Unit

    /** @see [[Router.navigateTo]] */
    def navigateTo(
      page: BasePage,
      replaceState: Boolean = false
    ): Binder[Element]

    /** @see [[Router.navigateTo]] */
    def navigateTo(
      pageSignal: Signal[BasePage],
      replaceState: Boolean
    ): Binder[Element]

    /** @see [[Router.navigateTo]] */
    def navigateTo(
      pageSignal: Signal[BasePage]
    ): Binder[Element]
  }

  /** The covariant side of the router. */
  trait Out[+BasePage] extends Shared {
    /** @see [[Router.currentPageSignal]] */
    val currentPageSignal: StrictSignal[BasePage]

    /** @see [[Router.pageForAbsoluteUrl]] */
    def pageForAbsoluteUrl(url: String): Option[BasePage]

    /** @see [[Router.pageForRelativeUrl]] */
    def pageForRelativeUrl(url: String): Option[BasePage]
  }

  /** The full router. */
  trait All[BasePage] extends Router.In[BasePage] with Router.Out[BasePage]

  /** Like Route.fragmentBasePath, but can be used locally with file:// URLs */
  def localFragmentBasePath: String = {
    if (canonicalDocumentOrigin == "file://") {
      dom.window.location.pathname + "#"
    } else {
      Route.fragmentBasePath
    }
  }

  /** For the `reconcileInitialPage` Router param: start on the page saved in the history entry,
    * keeping data that isn't in the URL. This is the default.
    */
  def useSavedPage[Page]: (Page, Page) => Page = (savedPage, _) => savedPage

  /** For the `reconcileInitialPage` Router param: always start on the page from the URL, as
    * Waypoint did before v10.0.0. Data that isn't in the URL is lost on reload.
    */
  def useUrlPage[Page]: (Page, Page) => Page = (_, urlPage) => urlPage

  private val throwOnUnknownUrl = (url: String) => {
    throw new WaypointException("Unable to parse URL into a Page, it does not match any routes: " + url)
  }

  /** In Firefox, `file://` URLs have "null" (a string) as location.origin instead of "file://" like in Chrome or Safari.
    * This helper fixes this discrepancy.
    */
  private val canonicalDocumentOrigin: String = {
    if (dom.document.location.protocol == "file:") "file://" else dom.document.location.origin
  }
}
