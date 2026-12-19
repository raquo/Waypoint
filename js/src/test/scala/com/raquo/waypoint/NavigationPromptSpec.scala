package com.raquo.waypoint

import com.raquo.laminar.api.L._
import com.raquo.laminar.nodes.RootNode
import com.raquo.waypoint.fixtures.AppPage._
import com.raquo.waypoint.fixtures.{AppPage, FreshHistorySpec, HistoryProbe, HistorySpy}
import com.raquo.waypoint.navigation.NavigationKind
import org.scalajs.dom

import scala.collection.mutable
import scala.concurrent.{Future, Promise}
import scala.scalajs.js

/** Tests of [[NavigationPrompt]], with a real router.
  *
  * Most tests use router-initiated navigations (`pushState`), which are applied synchronously.
  * The "Back / Forward" tests use the browser's own history, see `BrowserNavigationSpec`.
  * The "rendered with Laminar" tests render the dialog as the README suggests, into the real DOM.
  */
class NavigationPromptSpec extends FreshHistorySpec {

  /** Stands in for the app's dialog state: the open dialogs, as their answers. */
  private class Dialogs {

    val openVar: Var[List[NavigationPrompt.Answer]] = Var(Nil)

    var opens: Int = 0

    var closes: Int = 0

    def ask(): EventStream[Boolean] = NavigationPrompt.ask { answer =>
      opens += 1
      openVar.update(_ :+ answer)
      () => {
        closes += 1
        openVar.update(_.filterNot(_ eq answer))
      }
    }

    def single: NavigationPrompt.Answer = {
      openVar.now() should have size 1
      openVar.now().head
    }
  }

  // -- Rendering helpers --

  /** Apps mounted by the current test, unmounted after it. */
  private val mountedApps = mutable.Buffer[(dom.Element, RootNode)]()

  override protected def afterEach(): Unit = {
    try {
      mountedApps.foreach { case (container, root) =>
        root.unmount()
        container.remove()
      }
      mountedApps.clear()
    } finally {
      super.afterEach()
    }
  }

  /** Mounts `app` into a new container in the document, and returns the container. */
  private def mount(app: HtmlElement): dom.Element = {
    val container = dom.document.createElement("div")
    dom.document.body.appendChild(container)
    mountedApps += ((container, render(container, app)))
    container
  }

  /** Mount and unmount events of the rendered elements, in order. */
  private class MountLog {

    var events: List[String] = Nil

    /** Logs `"mount <name>"` and `"unmount <name>"` for the element that it's added to. */
    def logMounts(name: String): Modifier[HtmlElement] = {
      onMountUnmountCallback(
        mount = _ => events = events :+ s"mount $name",
        unmount = _ => events = events :+ s"unmount $name"
      )
    }

    /** Returns the events logged since the last call, and forgets them. */
    def take(): List[String] = {
      val result = events
      events = Nil
      result
    }
  }

  /** Logs the page of each request that `prompt.signal` emits. Returns the log so far. */
  private def logRequests[Data](prompt: NavigationPrompt[AppPage, Data]): () => List[Option[AppPage]] = {
    var log = List.empty[Option[AppPage]]
    prompt.signal.foreach(r => log = log :+ r.map(_.nav.toPage))(using testOwner)
    () => log
  }

  /** Logs the current page and whether a request is open, as they change together. Returns the log so far. */
  private def logPageAndOpen[Data](router: Router[AppPage], prompt: NavigationPrompt[AppPage, Data]): () => List[String] = {
    var log = List.empty[String]
    router.currentPageSignal.combineWith(prompt.signal.map(_.isDefined)).foreach {
      case (page, isOpen) => log = log :+ s"$page open=$isOpen"
    }(using testOwner)
    () => log
  }

  /** The dialog, as in the README: the data, the navigation, and the two buttons. */
  private def renderDialog(request: NavigationPrompt.Request[AppPage, String], log: MountLog): HtmlElement = {
    div(
      cls("dialog"),
      log.logMounts(s"dialog ${request.nav.toPage}"),
      p(request.data),
      p(s"${request.nav.kind}: ${request.nav.toRelativeUrl}"),
      button(cls("stay"), "Stay", onClick --> { _ => request.prevent() }),
      button(cls("leave"), "Leave", onClick --> { _ => request.allow() })
    )
  }

  /** The app's page view, which shows the current page. */
  private def renderPage(page: AppPage, log: MountLog, content: Modifier[HtmlElement] = emptyMod): HtmlElement = {
    div(cls("page"), log.logMounts(s"page $page"), page.toString, content)
  }

  /** The app as in the README's example: the page view, and the dialog at the root of the app. */
  private def renderApp(router: Router[AppPage], prompt: NavigationPrompt[AppPage, String], log: MountLog): HtmlElement = {
    div(
      child <-- router.currentPageSignal.map(renderPage(_, log)),
      child.maybe <-- prompt.signal.mapSome(renderDialog(_, log))
    )
  }

  private def dialogs(container: dom.Element): List[dom.Element] = {
    container.querySelectorAll(".dialog").toList
  }

  /** Clicks a button of the only dialog in `container`, like the user does. */
  private def clickInDialog(container: dom.Element, buttonCls: String): Unit = {
    val dialog = dialogs(container) match {
      case List(dialog) => dialog
      case other => fail(s"Expected one dialog, found ${other.size}")
    }
    click(dialog.querySelector(s"button.$buttonCls"))
  }

  private def click(el: dom.Element): Unit = {
    el.dispatchEvent(new dom.MouseEvent("click", new dom.MouseEventInit {
      bubbles = true
    }))
    ()
  }

  /** Completes after `ms` milliseconds, e.g. to answer later, as after saving. */
  private def delay(ms: Double): Future[Unit] = {
    val promise = Promise[Unit]()
    js.timers.setTimeout(ms)(promise.success(()))
    promise.future
  }

  describe("new NavigationPrompt") {

    it("opens a prompt with the navigation and the context, and keeps the page when the user prevents") {
      val prompt = new NavigationPrompt[AppPage, String]
      val router = makeRouter(preventNavigation = nav => prompt.ask(nav, "Discard?"))

      prompt.signal.now() shouldBe None

      router.pushState(LoginPage)

      val request = prompt.signal.now().get
      request.data shouldBe "Discard?"
      request.nav.fromPage shouldBe LibraryPage(700)
      request.nav.toPage shouldBe LoginPage
      request.nav.kind shouldBe NavigationKind.Push
      request.isLive shouldBe true

      request.prevent()

      request.isLive shouldBe false
      prompt.signal.now() shouldBe None
      expectCurrent(router, LibraryPage(700), "/app/library/700", navigationIndex = 0)
    }

    it("closes the prompt before the page changes when the user allows") {
      val prompt = new NavigationPrompt[AppPage, Unit]
      val router = makeRouter(preventNavigation = nav => prompt.ask(nav))

      val log = logPageAndOpen(router, prompt)

      router.pushState(LoginPage)
      prompt.signal.now().get.allow()

      log() shouldBe List(
        "LibraryPage(700) open=false",
        "LibraryPage(700) open=true",
        "LibraryPage(700) open=false",
        "LoginPage open=false"
      )
      expectCurrent(router, LoginPage, "/hello/login", navigationIndex = 1)
    }

    it("replaces the prompt of a navigation that another navigation replaced") {
      val prompt = new NavigationPrompt[AppPage, Unit]
      val router = makeRouter(preventNavigation = nav => prompt.ask(nav))

      router.pushState(LoginPage)
      val first = prompt.signal.now().get

      router.pushState(SignupPage)
      val second = prompt.signal.now().get

      second.nav.toPage shouldBe SignupPage
      first.isLive shouldBe false

      second.allow()

      prompt.signal.now() shouldBe None
      expectCurrent(router, SignupPage, "/signup/test", navigationIndex = 1)
    }

    it("keeps the newest prompt when navigations are requested inside a transaction") {
      // Inside a transaction, Var updates are deferred to new transactions. The old prompt's close
      // and the new prompt's open must still end with the new prompt open.
      val prompt = new NavigationPrompt[AppPage, Unit]
      val router = makeRouter(preventNavigation = nav => prompt.ask(nav))
      val bus = new EventBus[AppPage]
      val sub = bus.events.foreach(router.pushState(_))(using testOwner)

      bus.emit(LoginPage)
      prompt.signal.now().map(_.nav.toPage) shouldBe Some(LoginPage)

      bus.emit(SignupPage)
      prompt.signal.now().map(_.nav.toPage) shouldBe Some(SignupPage)

      prompt.signal.now().get.prevent()

      prompt.signal.now() shouldBe None
      sub.kill()
      expectCurrent(router, LibraryPage(700), "/app/library/700", navigationIndex = 0)
    }
  }

  describe("NavigationPrompt.ask (lower-level)") {

    it("opens the dialog when the router asks, and keeps the page when the user prevents") {
      val dialogs = new Dialogs
      val router = makeRouter(preventNavigation = _ => dialogs.ask())

      dialogs.opens shouldBe 0

      router.pushState(LoginPage)

      dialogs.opens shouldBe 1
      val answer = dialogs.single
      answer.isLive shouldBe true
      router.currentPageSignal.now() shouldBe LibraryPage(700)

      answer.prevent()
      answer.allow() // ignored, e.g. a second click on a dialog that's fading out

      answer.isLive shouldBe false
      dialogs.openVar.now() shouldBe Nil
      dialogs.closes shouldBe 1
      expectCurrent(router, LibraryPage(700), "/app/library/700", navigationIndex = 0)
    }

    it("closes the dialog before the router acts on the answer, and only once") {
      var answerOpt: Option[NavigationPrompt.Answer] = None
      var pagesWhenClosed: List[AppPage] = Nil

      lazy val router: Router[AppPage] = makeRouter(preventNavigation = _ => NavigationPrompt.ask { answer =>
        answerOpt = Some(answer)
        () => pagesWhenClosed = pagesWhenClosed :+ router.currentPageSignal.now()
      })

      router.pushState(LoginPage)
      answerOpt.get.allow()

      // Closed once, while the app was still showing the page we left
      pagesWhenClosed shouldBe List(LibraryPage(700))
      expectCurrent(router, LoginPage, "/hello/login", navigationIndex = 1)
    }

    it("closes the dialog of a navigation that another navigation replaced, and ignores its answer") {
      val dialogs = new Dialogs
      val router = makeRouter(preventNavigation = _ => dialogs.ask())

      router.pushState(LoginPage)
      val first = dialogs.single

      router.pushState(SignupPage)
      val second = dialogs.single

      first.isLive shouldBe false
      second.isLive shouldBe true
      dialogs.opens shouldBe 2
      dialogs.closes shouldBe 1

      first.allow() // stale dialog: does nothing

      router.currentPageSignal.now() shouldBe LibraryPage(700)
      dialogs.single shouldBe theSameInstanceAs(second)

      second.allow()

      dialogs.openVar.now() shouldBe Nil
      dialogs.closes shouldBe 2
      expectCurrent(router, SignupPage, "/signup/test", navigationIndex = 1)
    }

    it("closes the dialog when `openF` answers at once") {
      var closes = 0
      val router = makeRouter(preventNavigation = _ => NavigationPrompt.ask { answer =>
        answer.allow()
        () => closes += 1
      })

      router.pushState(LoginPage)

      closes shouldBe 1
      expectCurrent(router, LoginPage, "/hello/login", navigationIndex = 1)
    }

    it("allows the navigation and reports the error when `openF` throws") {
      val err = new Exception("open failed")
      val router = makeRouter(preventNavigation = _ => NavigationPrompt.ask { _ => throw err })

      router.pushState(LoginPage)

      takeUnhandledErrors() shouldBe List(err)
      expectCurrent(router, LoginPage, "/hello/login", navigationIndex = 1)
    }

    it("reports the error and still answers when `closeF` throws") {
      val err = new Exception("close failed")
      var answerOpt: Option[NavigationPrompt.Answer] = None
      val router = makeRouter(preventNavigation = _ => NavigationPrompt.ask { answer =>
        answerOpt = Some(answer)
        () => throw err
      })

      router.pushState(LoginPage)
      answerOpt.get.allow()

      takeUnhandledErrors() shouldBe List(err)
      expectCurrent(router, LoginPage, "/hello/login", navigationIndex = 1)
    }
  }

  describe("new NavigationPrompt, more") {

    it("emits the request when the router asks, and None when the user answers") {
      val prompt = new NavigationPrompt[AppPage, Unit]
      val router = makeRouter(preventNavigation = nav => prompt.ask(nav))

      val log = logRequests(prompt)

      router.pushState(LoginPage)
      prompt.signal.now().get.prevent()

      log() shouldBe List(None, Some(LoginPage), None)
    }

    it("goes from the old request straight to the new one when a navigation replaces another") {
      val prompt = new NavigationPrompt[AppPage, Unit]
      val router = makeRouter(preventNavigation = nav => prompt.ask(nav))

      val log = logRequests(prompt)

      router.pushState(LoginPage)
      router.pushState(SignupPage)
      router.replaceState(TextPage("c"))

      log() shouldBe List(None, Some(LoginPage), Some(SignupPage), Some(TextPage("c")))
    }

    it("goes from the old request straight to the new one inside a transaction") {
      val prompt = new NavigationPrompt[AppPage, Unit]
      val router = makeRouter(preventNavigation = nav => prompt.ask(nav))
      val bus = new EventBus[AppPage]
      bus.events.foreach(router.pushState(_))(using testOwner)

      val log = logRequests(prompt)

      bus.emit(LoginPage)
      bus.emit(SignupPage)

      log() shouldBe List(None, Some(LoginPage), Some(SignupPage))
    }

    it("closes the prompt before the page changes when the navigation that replaced it is allowed right away") {
      val prompt = new NavigationPrompt[AppPage, Unit]
      val router = makeRouter(preventNavigation = nav =>
        if (nav.toPage == LoginPage) prompt.ask(nav) else EventStream.fromValue(false)
      )

      val log = logPageAndOpen(router, prompt)

      router.pushState(LoginPage)
      router.pushState(SignupPage)

      log() shouldBe List(
        "LibraryPage(700) open=false",
        "LibraryPage(700) open=true",
        "LibraryPage(700) open=false",
        "SignupPage open=false"
      )
      expectCurrent(router, SignupPage, "/signup/test", navigationIndex = 1)
    }

    it("closes the prompt when the navigation that replaced it is prevented right away") {
      val prompt = new NavigationPrompt[AppPage, Unit]
      val router = makeRouter(preventNavigation = nav =>
        if (nav.toPage == LoginPage) prompt.ask(nav) else EventStream.fromValue(true)
      )

      val log = logRequests(prompt)

      router.pushState(LoginPage)
      router.pushState(SignupPage)

      log() shouldBe List(None, Some(LoginPage), None)
      expectCurrent(router, LibraryPage(700), "/app/library/700", navigationIndex = 0)
    }

    it("closes the prompt before the page changes when `preventNavigation` throws for the navigation that replaced it") {
      val err = new Exception("guard failed")
      val prompt = new NavigationPrompt[AppPage, Unit]
      val router = makeRouter(preventNavigation = nav =>
        if (nav.toPage == LoginPage) prompt.ask(nav) else throw err
      )

      val log = logPageAndOpen(router, prompt)

      router.pushState(LoginPage)
      router.pushState(SignupPage)

      takeUnhandledErrors() shouldBe List(err)
      log() shouldBe List(
        "LibraryPage(700) open=false",
        "LibraryPage(700) open=true",
        "LibraryPage(700) open=false",
        "SignupPage open=false"
      )
      expectCurrent(router, SignupPage, "/signup/test", navigationIndex = 1)
    }

    it("ignores answers to the request of a navigation that another navigation replaced") {
      val prompt = new NavigationPrompt[AppPage, Unit]
      val router = makeRouter(preventNavigation = nav => prompt.ask(nav))

      router.pushState(LoginPage)
      val first = prompt.signal.now().get
      router.pushState(SignupPage)
      val second = prompt.signal.now().get

      first.allow()
      first.prevent()
      first.resolve(prevent = false)

      prompt.signal.now().get shouldBe theSameInstanceAs(second)
      second.isLive shouldBe true
      expectCurrent(router, LibraryPage(700), "/app/library/700", navigationIndex = 0)
    }

    it("answers with `resolve`") {
      val prompt = new NavigationPrompt[AppPage, Unit]
      val router = makeRouter(preventNavigation = nav => prompt.ask(nav))

      router.pushState(LoginPage)
      prompt.signal.now().get.resolve(prevent = true)

      prompt.signal.now() shouldBe None
      expectCurrent(router, LibraryPage(700), "/app/library/700", navigationIndex = 0)

      router.pushState(LoginPage)
      prompt.signal.now().get.resolve(prevent = false)

      prompt.signal.now() shouldBe None
      expectCurrent(router, LoginPage, "/hello/login", navigationIndex = 1)
    }

    it("lets the user answer later, e.g. after saving") {
      val prompt = new NavigationPrompt[AppPage, Unit]
      val router = makeRouter(preventNavigation = nav => prompt.ask(nav))

      router.pushState(LoginPage)
      val request = prompt.signal.now().get

      delay(10).map { _ =>
        // Still waiting
        prompt.signal.now().get shouldBe theSameInstanceAs(request)
        router.currentPageSignal.now() shouldBe LibraryPage(700)

        request.allow()

        prompt.signal.now() shouldBe None
        expectCurrent(router, LoginPage, "/hello/login", navigationIndex = 1)
      }
    }

    it("ignores a late answer if the user navigated elsewhere in the meantime") {
      val prompt = new NavigationPrompt[AppPage, Unit]
      val router = makeRouter(preventNavigation = nav => prompt.ask(nav))

      router.pushState(LoginPage)
      val saving = prompt.signal.now().get

      router.pushState(SignupPage)
      val second = prompt.signal.now().get

      delay(10).map { _ =>
        saving.allow() // saving finished, too late

        prompt.signal.now().get shouldBe theSameInstanceAs(second)
        expectCurrent(router, LibraryPage(700), "/app/library/700", navigationIndex = 0)
      }
    }

    it("opens only while the returned stream is listened to, not when `ask` is called") {
      val prompt = new NavigationPrompt[AppPage, Unit]
      val nav = NavigationEvent[AppPage](LibraryPage(700), LoginPage, NavigationKind.Push, "/hello/login")

      val stream = prompt.ask(nav)
      prompt.signal.now() shouldBe None

      val sub = stream.foreach(_ => ())(using testOwner)
      prompt.signal.now().map(_.nav) shouldBe Some(nav)
      val request = prompt.signal.now().get

      sub.kill()
      prompt.signal.now() shouldBe None
      request.isLive shouldBe false
    }

    it("stays closed for navigations that `preventNavigation` doesn't ask about") {
      val prompt = new NavigationPrompt[AppPage, Unit]
      val router = makeRouter(preventNavigation = nav =>
        if (nav.toPage == LoginPage) prompt.ask(nav) else EventStream.fromValue(false)
      )

      val log = logRequests(prompt)

      router.pushState(SignupPage)

      log() shouldBe List(None)
      expectCurrent(router, SignupPage, "/signup/test", navigationIndex = 1)
    }
  }

  describe("NavigationPrompt.ask (lower-level), more") {

    it("closes the old dialog before it opens the new one when a navigation replaces another") {
      // Unlike `new NavigationPrompt`, in case the app's dialogs share something that can't be
      // open twice, e.g. a dialog library with a single dialog.
      var events = List.empty[String]
      val router = makeRouter(preventNavigation = nav => NavigationPrompt.ask { _ =>
        events = events :+ s"open ${nav.toPage}"
        () => events = events :+ s"close ${nav.toPage}"
      })

      router.pushState(LoginPage)
      router.pushState(SignupPage)

      events shouldBe List("open LoginPage", "close LoginPage", "open SignupPage")
    }

    it("answers with `resolve`") {
      val dialogs = new Dialogs
      val router = makeRouter(preventNavigation = _ => dialogs.ask())

      router.pushState(LoginPage)
      dialogs.single.resolve(prevent = true)
      expectCurrent(router, LibraryPage(700), "/app/library/700", navigationIndex = 0)

      router.pushState(LoginPage)
      dialogs.single.resolve(prevent = false)

      dialogs.openVar.now() shouldBe Nil
      dialogs.closes shouldBe 2
      expectCurrent(router, LoginPage, "/hello/login", navigationIndex = 1)
    }
  }

  describe("rendered with Laminar") {

    it("mounts the dialog when the router asks, and unmounts it when the user clicks Stay") {
      val prompt = new NavigationPrompt[AppPage, String]
      val router = makeRouter(preventNavigation = nav => prompt.ask(nav, "Discard?"))
      val log = new MountLog
      val container = mount(renderApp(router, prompt, log))

      log.take() shouldBe List("mount page LibraryPage(700)")
      dialogs(container) shouldBe Nil

      router.pushState(LoginPage)

      log.take() shouldBe List("mount dialog LoginPage")
      dialogs(container).map(_.textContent) shouldBe List("Discard?Push: /hello/loginStayLeave")

      clickInDialog(container, "stay")

      log.take() shouldBe List("unmount dialog LoginPage")
      dialogs(container) shouldBe Nil
      expectCurrent(router, LibraryPage(700), "/app/library/700", navigationIndex = 0)

      // It opens again for the next navigation
      router.pushState(SignupPage)

      log.take() shouldBe List("mount dialog SignupPage")
      dialogs(container) should have size 1
    }

    it("unmounts the dialog before the next page's view mounts when the user clicks Leave") {
      val prompt = new NavigationPrompt[AppPage, String]
      val router = makeRouter(preventNavigation = nav => prompt.ask(nav, "Discard?"))
      val log = new MountLog
      val container = mount(renderApp(router, prompt, log))

      router.pushState(LoginPage)
      log.take()

      clickInDialog(container, "leave")

      log.take() shouldBe List(
        "unmount dialog LoginPage",
        "unmount page LibraryPage(700)",
        "mount page LoginPage"
      )
      dialogs(container) shouldBe Nil
      expectCurrent(router, LoginPage, "/hello/login", navigationIndex = 1)
    }

    it("replaces the dialog when another navigation replaces the request, and ignores clicks on the old one") {
      val prompt = new NavigationPrompt[AppPage, String]
      val router = makeRouter(preventNavigation = nav => prompt.ask(nav, "Discard?"))
      val log = new MountLog
      val container = mount(renderApp(router, prompt, log))
      log.take()

      router.pushState(LoginPage)
      val oldLeaveButton = dialogs(container).head.querySelector("button.leave")

      router.pushState(SignupPage)

      log.take() shouldBe List("mount dialog LoginPage", "unmount dialog LoginPage", "mount dialog SignupPage")
      dialogs(container).map(_.textContent) shouldBe List("Discard?Push: /signup/testStayLeave")

      click(oldLeaveButton) // e.g. the user clicked the old dialog as it was fading out

      log.take() shouldBe Nil
      expectCurrent(router, LibraryPage(700), "/app/library/700", navigationIndex = 0)

      clickInDialog(container, "leave")

      dialogs(container) shouldBe Nil
      expectCurrent(router, SignupPage, "/signup/test", navigationIndex = 1)
    }

    it("navigates once when the user double-clicks Leave") {
      val prompt = new NavigationPrompt[AppPage, String]
      val router = makeRouter(preventNavigation = nav => prompt.ask(nav, "Discard?"))
      val log = new MountLog
      val container = mount(renderApp(router, prompt, log))

      router.pushState(LoginPage)
      val leaveButton = dialogs(container).head.querySelector("button.leave")
      val historyLengthBefore = HistoryProbe.length

      click(leaveButton)
      click(leaveButton)

      HistoryProbe.length shouldBe (historyLengthBefore + 1)
      dialogs(container) shouldBe Nil
      expectCurrent(router, LoginPage, "/hello/login", navigationIndex = 1)
    }

    it("works with the dialog rendered inside the page's own view") {
      // As the README suggests: the guard only asks when leaving the page that renders the dialog.
      val prompt = new NavigationPrompt[AppPage, String]
      val router = makeRouter(preventNavigation = nav =>
        nav.fromPage match {
          case LibraryPage(_) => prompt.ask(nav, "Discard?")
          case _ => EventStream.fromValue(false)
        }
      )
      val log = new MountLog
      val container = mount(div(
        child <-- router.currentPageSignal.map {
          case page: LibraryPage =>
            renderPage(page, log, child.maybe <-- prompt.signal.mapSome(renderDialog(_, log)))
          case page =>
            renderPage(page, log)
        }
      ))
      log.take()

      router.pushState(LoginPage)

      log.take() shouldBe List("mount dialog LoginPage")
      container.querySelectorAll(".page .dialog").length shouldBe 1

      clickInDialog(container, "stay")

      log.take() shouldBe List("unmount dialog LoginPage")

      router.pushState(LoginPage)
      log.take() shouldBe List("mount dialog LoginPage")

      clickInDialog(container, "leave")

      log.take() shouldBe List(
        "unmount dialog LoginPage",
        "unmount page LibraryPage(700)",
        "mount page LoginPage"
      )
      dialogs(container) shouldBe Nil
      expectCurrent(router, LoginPage, "/hello/login", navigationIndex = 1)
    }
  }

  describe("Back / Forward") {

    /** Asks about Back / Forward only, so that the tests can push their starting entries. */
    def askOnBrowserMoves(prompt: NavigationPrompt[AppPage, String])(nav: NavigationEvent[AppPage]): EventStream[Boolean] = {
      nav.kind match {
        case NavigationKind.Back | NavigationKind.Forward => prompt.ask(nav, "Discard?")
        case _ => EventStream.fromValue(false)
      }
    }

    it("asks about a Back in the dialog, and undoes the Back when the user clicks Stay") {
      val prompt = new NavigationPrompt[AppPage, String]
      val router = makeRouter(preventNavigation = askOnBrowserMoves(prompt))
      val log = new MountLog
      val container = mount(renderApp(router, prompt, log))

      router.pushState(LoginPage) // index 1
      router.pushState(SignupPage) // index 2
      log.take()

      HistorySpy.useAsync { spy =>
        HistoryProbe
          .afterPopStates(1) { spy.browserBack() }
          .flatMap { _ =>
            log.take() shouldBe List("mount dialog LoginPage")
            dialogs(container).map(_.textContent) shouldBe List("Discard?Back: /hello/loginStayLeave")
            router.currentPageSignal.now() shouldBe SignupPage

            // Two popstates: the Back, and the router's undo of it
            HistoryProbe.afterPopStates(1) { clickInDialog(container, "stay") }
          }
          .map { _ =>
            spy.moves shouldBe List(1)
            log.take() shouldBe List("unmount dialog LoginPage")
            dialogs(container) shouldBe Nil
            expectCurrent(router, SignupPage, "/signup/test", navigationIndex = 2)
          }
      }
    }

    it("replaces the dialog when a second Back replaces the first, and commits the second Back on Leave") {
      val prompt = new NavigationPrompt[AppPage, String]
      val router = makeRouter(preventNavigation = askOnBrowserMoves(prompt))
      val log = new MountLog
      val container = mount(renderApp(router, prompt, log))

      val emitted = logRequests(prompt)

      router.pushState(LoginPage) // index 1
      router.pushState(SignupPage) // index 2
      router.pushState(TextPage("c")) // index 3
      log.take()

      HistorySpy.useAsync { spy =>
        HistoryProbe
          .afterPopStates(1) { spy.browserBack() } // to index 2, pending
          .flatMap { _ =>
            log.take() shouldBe List("mount dialog SignupPage")
            HistoryProbe.afterPopStates(1) { spy.browserBack() } // to index 1, replaces it
          }
          .map { _ =>
            log.take() shouldBe List("unmount dialog SignupPage", "mount dialog LoginPage")
            emitted() shouldBe List(None, Some(SignupPage), Some(LoginPage))
            dialogs(container).map(_.textContent) shouldBe List("Discard?Back: /hello/loginStayLeave")
            router.currentPageSignal.now() shouldBe TextPage("c")

            clickInDialog(container, "leave")

            spy.moves shouldBe Nil
            log.take() shouldBe List(
              "unmount dialog LoginPage",
              "unmount page TextPage(c)",
              "mount page LoginPage"
            )
            expectCurrent(router, LoginPage, "/hello/login", navigationIndex = 1)
          }
      }
    }

    it("closes the dialog when the user goes Forward again, back to the page that the app shows") {
      val prompt = new NavigationPrompt[AppPage, String]
      val router = makeRouter(preventNavigation = askOnBrowserMoves(prompt))
      val log = new MountLog
      val container = mount(renderApp(router, prompt, log))

      router.pushState(LoginPage) // index 1
      router.pushState(SignupPage) // index 2
      log.take()

      HistorySpy.useAsync { spy =>
        HistoryProbe
          .afterPopStates(1) { spy.browserBack() }
          .flatMap { _ =>
            log.take() shouldBe List("mount dialog LoginPage")
            HistoryProbe.afterPopStates(1) { spy.browserForward() }
          }
          .map { _ =>
            spy.moves shouldBe Nil
            log.take() shouldBe List("unmount dialog LoginPage")
            prompt.signal.now() shouldBe None
            dialogs(container) shouldBe Nil
            expectCurrent(router, SignupPage, "/signup/test", navigationIndex = 2)
          }
      }
    }
  }
}
