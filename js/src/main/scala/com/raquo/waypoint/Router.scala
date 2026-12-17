package com.raquo.waypoint

import com.raquo.laminar.api.L._
import com.raquo.waypoint.navigation.{NavigationKind, NavigationRequest, PendingNavigation}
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

  /** Sequential index of the history entry the app has navigated to — the entry whose page the
    * app shows. The router saves an index into every history entry it writes, so that on
    * `popState`, it can tell Back from Forward by comparing the entry's index with this one.
    * Nothing else can: two adjacent entries can share a URL.
    *
    * Tracks the *committed* position, not the browser's current one. The browser moves
    * before it tells us (a `popState` arrives after the fact), and we may refuse to follow, so
    * during a pending or prevented navigation the two disagree. Holding this still until a
    * navigation commits is what lets [[restoreCommittedEntry]] know where to return to, however
    * far the browser has wandered.
    */
  private var committedIndex: Int = 0

  /** Index of the history entry the browser is on, as opposed to the one the app is on
    * ([[committedIndex]]). They differ whenever the browser has moved and we have not followed:
    * while a guard is deciding about a Back, and after, if we decided against it, until the undo
    * traversal lands.
    *
    * Remembered rather than looked up. `history.state` describes the entry the browser is on, but
    * only the one it is on *right now*, which during a `popState` need not be the entry that event
    * is about: the browser processes queued traversals faster than it delivers their events, so
    * `history.state` can be one or more entries ahead of `ev.state`. Measured in Chrome, with two
    * Backs pressed in quick succession.
    */
  private var browserIndex: Int = 0

  /** True from when we call `history.go` to undo a prevented browser navigation (see
    * [[restoreCommittedEntry]]), until the browser is back on the entry the app is on, or the
    * next navigation is committed.
    *
    * We don't use this flag to spot the `popState` caused by our undo, e.g. "while the flag
    * is set, ignore the next `popState`". That breaks in two ways:
    *  - The user can press Back / Forward again before our undo lands. Then the next
    *    `popState` is caused by the user's press, not by our undo, and we would ignore it.
    *  - The browser can merge our undo and the user's press into one move, and fire just one
    *    `popState` for both. Then no `popState` comes from our undo alone, and the flag would
    *    stay set and make us ignore a later Back / Forward.
    * Instead, we check where the browser landed (see [[isCommittedEntry]]).
    *
    * We only use this flag in two places:
    *  - In [[isCommittedEntry]], if the app's entry has no index of ours (other code replaced
    *    its state), we can only recognize it by its URL. We only do that while an undo is on
    *    its way.
    *  - In [[handlePopState]], when the browser lands on the app's entry, the flag tells us
    *    whether that's most likely our undo (we keep any pending navigation), or the user
    *    (we cancel it).
    */
  private var undoInFlight: Boolean = false

  /** Relative URL of the entry [[committedIndex]] refers to, as the browser saved it. Only
    * needed to recognize an undo that lands on an entry without our index. The router saves its
    * index into every entry the app is on, so this only happens if other code replaced that
    * entry's state.
    */
  private var committedRelativeUrl: String = ""

  /** If defined, a navigation request is still pending because `preventNavigation` has not
    * answered about it yet. A navigation requested while it is pending supersedes it.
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

      // Needed even if the URL matches no route, see `committedRelativeUrl` docs.
      committedRelativeUrl = Utils.makeRelativeUrl(origin, initialUrl)

      // If the page was reloaded, or the user came back to it from another site, the current
      // history entry already has an index that we saved earlier. Keep it: the entries around
      // it have indexes relative to it, and Back / Forward to them will fire popState.
      // Otherwise, this is a new entry, and we start counting from 0.
      val initialIndex = codec.decodeIndex(dom.window.history.state).getOrElse(0)
      committedIndex = initialIndex
      browserIndex = initialIndex

      val initialPageTry = initialPageForUrl(initialUrl)

      // Save our index in this entry, and the page if we have one, whether the page matched a
      // route or came from `routeFallback`. Otherwise the entry has no index of ours (e.g. its
      // state is null), and when the user goes Back to it, it looks like a new hash change
      // entry, i.e. a step forward.
      // We keep the current URL, rather than the page's canonical URL, because the current
      // URL might have query params that the page does not track.
      initialPageTry match {
        case Success(page) =>
          val maybePageTitle = pageTitleOpt(page)
          dom.window.history.replaceState(
            statedata = encodeStateOrIndexOnly(initialIndex, page),
            title = maybePageTitle.getOrElse(dom.document.title),
            url = committedRelativeUrl
          )
          maybePageTitle.foreach(replacePageTitle)
        case Failure(_) =>
          // `routeFallback` threw, so we have no page, but we still save the index.
          dom.window.history.replaceState(
            statedata = codec.encodeIndexOnly(initialIndex),
            title = dom.document.title,
            url = committedRelativeUrl
          )
      }

      initialPageTry
    }

    EventStream
      .merge(pageBus.events, forcedPage)
      .startWithTry(initialPage)
      .observe(using owner)
  }

  // --

  popStateEvents.foreach(handlePopState)(using owner)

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
    Try(submitNavigation(navigationRequestFromPage(page, replace = false))) match {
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
    Try(submitNavigation(navigationRequestFromPage(page, replace = true))) match {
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
      relativeUrl = relativeUrlForPage(page),
      pageTitleOpt = pageTitleOpt(page),
      // We count from the entry the browser is on, not the one the app is on. Usually that's
      // the same entry. It's not when the user went Back / Forward, and `preventNavigation`
      // has not answered about that yet: the browser has already moved, and `pushState` adds
      // the new entry after the one the browser is on.
      destinationIndex = if (replace) browserIndex else browserIndex + 1
    )
  }

  /** Handles the window's popstate event. Note:
    * - this event is fired when user navigates with back / forward browser functionality
    * - this event is fired when user changes the fragment / hash of the URL (e.g. by clicking a #link or editing the URL)
    * - this event is fired when the router undoes a prevented navigation with `history.go`
    * - this event is not fired for initial page load, or when we call pushState or replaceState
    */
  private def handlePopState(ev: dom.PopStateEvent): Unit = {
    // The browser has already moved, so the URL and `ev.state` describe where it now is.
    val relativeUrl = Utils.makeRelativeUrl(origin, currentUrl)

    // If the browser landed on the entry the app is on, there's no page to go to, so this is
    // not a navigation, and we don't ask `preventNavigation` about it. This happens when:
    //  - our undo of a prevented navigation lands;
    //  - the user presses Back while a navigation is pending, then Forward;
    //  - other code added an entry with `history.pushState` (e.g. so that Back closes a
    //    dialog), and the user presses Back.
    if (isCommittedEntry(codec.decodeIndex(ev.state), relativeUrl)) {
      if (undoInFlight) {
        // Most likely, this is our undo. If a navigation is pending now, it started after we
        // prevented the navigation we're undoing, so we keep it.
        undoInFlight = false
      } else {
        // The user came here. Like any Back / Forward, this replaces a pending navigation,
        // but there is no page to go to, so we just cancel it.
        pendingNavigationOpt.foreach(supersede)
      }
      browserIndex = committedIndex
      return
    }

    // Where the app is. The guard is asked about a move away from *this* entry, so this decides
    // whether the browser went back or forward as far as the app is concerned.
    val originIndex = committedIndex

    // Where the browser stood before this navigation. An entry carrying no index of ours gives
    // us nothing to place it by, so we assume the browser appended it right where it stood — as
    // a hash change does. This is the browser's position, not the app's: the same entry unless
    // this navigation arrives on top of another still waiting on the guard.
    val browserOriginIndex = browserIndex

    // Back / forward to an entry that has our index. The index tells us the direction.
    def traverseHistory(
      destinationPage: BasePage,
      destinationIndex: Int
    ): NavigationRequest[BasePage] = {
      val kind =
        if (destinationIndex < originIndex) {
          NavigationKind.Back
        } else {
          NavigationKind.Forward
        }
      new NavigationRequest[BasePage](
        page = destinationPage,
        kind = kind,
        relativeUrl = relativeUrl,
        pageTitleOpt = pageTitleOpt(destinationPage),
        destinationIndex = destinationIndex
      )
    }

    // An entry without our index. We assume that it's a new entry that the browser just added
    // after the current one, as it does for a hash change. When committed, we save the index
    // in this entry.
    def appendHashChange(
      page: BasePage
    ): NavigationRequest[BasePage] = {
      new NavigationRequest[BasePage](
        page = page,
        kind = NavigationKind.HashChange,
        relativeUrl = relativeUrl,
        pageTitleOpt = pageTitleOpt(page),
        destinationIndex = browserOriginIndex + 1
      )
    }

    // For entries whose state does not give us a page. Note: `routeFallback` can throw.
    def pageFromUrl(): BasePage =
      pageForAbsoluteUrl(currentUrl)
        .getOrElse(routeFallback(currentUrl))

    val requestTry = Try {
      val (maybeIndex, maybePageTry) = codec.decodeState(ev.state)

      // The state has a page, but we could not decode it, e.g. because a new version of the
      // app changed how pages are serialized, or because our field is broken, or because it's
      // other code's string state that we read as a page saved by an older Waypoint. We report
      // it, and get the page from the URL instead. When committed, we save the page again (see
      // `commitNavigation`), so that this error does not repeat next time.
      maybePageTry.foreach(_.failed.foreach(AirstreamError.sendUnhandledError))

      // If the state has no page (null state, we saved only the index, or it's other code's
      // object state without our field), or we could not decode it, we get the page from the URL.
      val destinationPage = maybePageTry.flatMap(_.toOption).getOrElse(pageFromUrl())

      maybeIndex match {
        case Some(destinationIndex) =>
          traverseHistory(destinationPage, destinationIndex)
        case None =>
          // The entry has no index of ours. Usually, the state is null, because this is a new
          // entry that the browser added for a hash change. (We save our state into every other
          // entry, including the initial one, so null state means a hash change.)
          // https://stackoverflow.com/a/33169145/2601788
          //
          // If the state is not null, this is Back / Forward to an existing entry that someone
          // else saved, e.g. Waypoint v10.0.0-M7 or older, or other code calling `pushState`.
          // (For an entry saved by an older Waypoint, we still get the page from its state, see
          // `decodeState`.) We don't know in which direction or how far, because the entry has
          // no index of ours. So we treat it like a hash change: a new entry right after the
          // current one. If the user went Back, that's wrong.
          appendHashChange(destinationPage)
      }
    }

    requestTry match {
      case Success(request) =>
        submitBrowserNavigation(request)
      case Failure(err) =>
        // We have no page for this entry (e.g. `routeFallback` threw), so the app stays on
        // its current page. But the browser did move, so we still update `browserIndex`.
        // If a navigation is still waiting for its guard, we cancel it, as we would for any
        // new navigation. It must not commit after the user has already moved elsewhere.
        AirstreamError.sendUnhandledError(err)
        pendingNavigationOpt.foreach(supersede)
        browserIndex = codec.decodeIndex(ev.state).getOrElse(browserOriginIndex + 1)
    }
  }

  /** Submits a navigation the browser has *already* performed, recording where it moved to
    * before we decide whether to keep it.
    */
  private def submitBrowserNavigation(request: NavigationRequest[BasePage]): Unit = {
    browserIndex = request.destinationIndex
    submitNavigation(request)
  }

  private def submitNavigation(request: NavigationRequest[BasePage]): Unit = {
    // Last one wins: a navigation requested while another awaits the guard supersedes it, rather
    // than being dropped in its favour. This matches other SPA routers (Vue Router reports the
    // loser as a `cancelled` failure, Angular as a `NavigationCancel` event), and is what an app
    // can work with: a guard is typically pending because a confirmation dialog is on screen, and
    // whatever the user does next — Back, a link, an app redirect — must be able to take over.
    // Dropping the newer request instead leaves the app wedged behind a question nobody answers.
    pendingNavigationOpt.foreach(supersede)

    val pending = new PendingNavigation(request)
    pendingNavigationOpt = Some(pending)

    // #Note `committedIndex` stays the same until this navigation completes, even if the browser already moved.
    //  If `preventNavigation` blocks this navigation, we take the browser back to `committedIndex`.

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
          // A guard stream that *emits* an error is handled the same way as a guard that *throws*
          // synchronously (the `Failure` branch below): report it as an unhandled Airstream error
          // and fail open. Without this the error would never resolve the pending navigation, and
          // the router would stay blocked forever.
          .recover[Boolean] { case err =>
            AirstreamError.sendUnhandledError(err)
            Some(false) // fail open
          }
          .take(1)
          .foreach(prevent => resolveNavigation(pending, prevent))(using owner)
        // A synchronous guard (the common `EventStream.fromValue` case) may have resolved this
        // navigation by now, before we got hold of its subscription. It doesn't if we're inside
        // an Airstream transaction (e.g. in a click handler): then the stream emits after it.
        if (pending.isResolved) {
          subscription.kill()
        } else {
          pending.holdGuard(subscription)
        }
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
        codec.decodeState(dom.window.history.state)._2 match {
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

  /** Whether an entry is the entry the app is on.
    *
    * @param entryIndexOpt    our index saved in the entry, if it has one
    * @param entryRelativeUrl the entry's URL
    */
  private def isCommittedEntry(
    entryIndexOpt: Option[Int],
    entryRelativeUrl: String
  ): Boolean = {
    entryIndexOpt match {
      case Some(entryIndex) =>
        entryIndex == committedIndex
      case None =>
        // The router saves its index into every entry the app is on, so if the app's entry has
        // no index, other code replaced its state. Then we can only recognize it by its URL.
        // We only trust a URL match while our undo is on its way. Otherwise, a different entry
        // that has the same URL, e.g. one that other code added with `history.pushState`,
        // would look like the app's entry.
        undoInFlight && entryRelativeUrl == committedRelativeUrl
    }
  }

  /** Abandons a pending navigation in favour of a newer one.
    *
    * Nothing is undone here. A superseded router-initiated navigation never touched the browser;
    * a superseded browser-initiated one left the browser somewhere the navigation now replacing
    * it is responsible for: another browser navigation has moved it on again, and a
    * router-initiated one builds on wherever it now stands (see [[navigationRequestFromPage]])
    * and brings it home if the guard refuses it (see [[restoreCommittedEntry]]).
    */
  private def supersede(pending: PendingNavigation[BasePage]): Unit = {
    pendingNavigationOpt = None
    pending.resolve() // Any answer arriving from its guard after this point is ignored.
  }

  private def resolveNavigation(pending: PendingNavigation[BasePage], prevent: Boolean): Unit = {
    // We don't expect this check to ever be false: `take(1)` lets `preventNavigation` answer
    // only once, and when a newer navigation replaces this one, we unsubscribe from the old
    // answer stream. The check is a safety net, so that we never act on one navigation twice,
    // even if one of those two things stops working.
    if (!pending.isResolved) {
      pending.resolve()
      if (pendingNavigationOpt.contains(pending)) {
        pendingNavigationOpt = None
      }
      if (prevent) {
        restoreCommittedEntry()
      } else {
        commitNavigation(pending.request)
      }
    }
  }

  /** Our history state for this page. If `serializePage` throws, we report the error, and save
    * only the index. That's enough to tell Back from Forward when the user returns to this
    * entry, and the page will then come from the entry's URL.
    */
  private def encodeStateOrIndexOnly(index: Int, page: BasePage): HistoryCodec.State = {
    Try(codec.encodeState(index, page)) match {
      case Success(state) =>
        state
      case Failure(err) =>
        AirstreamError.sendUnhandledError(err)
        codec.encodeIndexOnly(index)
    }
  }

  private def commitNavigation(pending: NavigationRequest[BasePage]): Unit = {
    setCommittedEntry(pending)

    @inline def encodedState: HistoryCodec.State = {
      encodeStateOrIndexOnly(pending.destinationIndex, pending.page)
    }

    def replaceEntry(state: HistoryCodec.State): Unit = {
      dom.window.history.replaceState(
        statedata = state,
        title = pending.pageTitleOpt.getOrElse(dom.document.title),
        url = pending.relativeUrl
      )
    }

    // Every kind of navigation saves the page into its history entry, so that the
    // history always holds what the app showed, in the current format.
    pending.kind match {
      case NavigationKind.Push =>
        dom.window.history.pushState(
          statedata = encodedState,
          title = pending.pageTitleOpt.getOrElse(dom.document.title),
          url = pending.relativeUrl
        )

      case NavigationKind.Replace =>
        replaceEntry(encodedState)

      case NavigationKind.HashChange =>
        // The browser created this entry, with no state of ours. Without our index in it, we
        // could not tell Back from Forward when the user returns to this entry.
        replaceEntry(encodedState)

      case NavigationKind.Back | NavigationKind.Forward =>
        // The browser already moved to this entry, and it already has our state. We still
        // write it again:
        // - If we could not decode the entry's page, this is required. Otherwise every visit
        //   to this entry fails to decode again.
        // - Otherwise, it's only for consistency: e.g. if the codec can still read an old
        //   format, this saves the page in the current one. We could skip it then.
        // If the page fails to encode, we report it. If the entry's page still decodes, we keep
        // it. Otherwise we save only the index, so that later visits don't report the decode
        // error again. (The entry already has our index: that's how we got here.)
        Try(codec.encodeState(pending.destinationIndex, pending.page)) match {
          case Success(state) =>
            replaceEntry(state)
          case Failure(err) =>
            AirstreamError.sendUnhandledError(err)
            if (!codec.decodeState(dom.window.history.state)._2.exists(_.isSuccess)) {
              replaceEntry(codec.encodeIndexOnly(pending.destinationIndex))
            }
        }
    }

    // We read the URL back from the browser, because the browser can change the URL that we
    // give it, e.g. it saves `?query=it's` as `?query=it%27s`. Then it matches the URL that
    // `handlePopState` gets when the browser returns to this entry.
    committedRelativeUrl = Utils.makeRelativeUrl(origin, currentUrl)

    pending.pageTitleOpt.foreach(replacePageTitle)
    pageBus.emit(pending.page)
  }

  /** Records where we are now, and forgets any undo that was aiming at where we used to be. */
  private def setCommittedEntry(pending: NavigationRequest[BasePage]): Unit = {
    committedIndex = pending.destinationIndex
    browserIndex = pending.destinationIndex
    undoInFlight = false
  }

  /** Brings the browser back to the entry the app is on, undoing whatever move it made that we
    * will not follow.
    *
    * It asks the same question whatever was refused — "where is the browser, and where should it
    * be?" — rather than inverting a particular navigation. A refused Back is the obvious case,
    * but a refused `pushState` needs it too: that push may have superseded a browser navigation,
    * leaving the browser a step away from us even though the push wrote nothing. When the browser
    * is already where it belongs (the usual case for a refused `pushState`), this does nothing.
    *
    * We move by the whole distance, not a step at a time. The browser can be several entries away
    * — a user can jump several at once from the Back-button menu, and it keeps moving while a
    * guard is pending. Stepping one at a time would get home eventually, but treat each entry it
    * crosses as a fresh navigation: one guard consultation, so potentially one prompt, per entry.
    * Going by delta is one traversal and one `popState`, however far we go.
    */
  private def restoreCommittedEntry(): Unit = {
    val delta = committedIndex - browserIndex
    if (delta != 0) { // .go(0) would reload the document – avoid that.
      undoInFlight = true
      dom.window.history.go(delta)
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
