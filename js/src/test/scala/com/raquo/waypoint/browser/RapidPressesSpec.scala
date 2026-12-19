package com.raquo.waypoint.browser

import com.raquo.laminar.api.L._
import com.raquo.waypoint.{NavigationEvent, Router}
import com.raquo.waypoint.fixtures.{AppPage, HistoryProbe, HistorySpy}
import com.raquo.waypoint.fixtures.AppPage._
import com.raquo.waypoint.navigation.NavigationKind
import org.scalajs.dom

import scala.concurrent.Future
import scala.scalajs.js

/** Several Back / Forward presses in quick succession, before the router has dealt with the first.
  *
  * Every burst test checks each `popstate`, right after the router handled it, not only where the
  * burst ends: the browser's entry still has its own page and index, and the router is either on
  * that entry (it committed) or on its own entry (it prevented, and asked for exactly one undo,
  * to its own entry). It also checks how many events the browser sent, to pin down when it
  * merges them.
  *
  * See [[BrowserNavigationSpec]] for how these tests work.
  */
class RapidPressesSpec extends BrowserNavigationSpec {

  /** The entries that [[pushFiveEntries]] makes, by index: page and URL. Index 0 is the entry
    * that `makeRouter` starts on.
    */
  private val entries: Vector[(AppPage, String)] = Vector(
    LibraryPage(700) -> "/app/library/700",
    LoginPage -> "/hello/login",
    SignupPage -> "/signup/test",
    TextPage("c") -> "/app/test/c",
    TextPage("d") -> "/app/test/d",
    TextPage("e") -> "/app/test/e"
  )

  private def indexOfPage(page: AppPage): Int = entries.indexWhere(_._1 == page)

  /** Pushes entries 1 to 5. The browser and the app end up on index 5. */
  private def pushFiveEntries(router: Router[AppPage]): Unit = {
    entries.drop(1).foreach { case (page, _) => router.pushState(page) }
    expectEntry(router, 5)
  }

  private def expectEntry(router: Router[AppPage], index: Int) = {
    val (page, url) = entries(index)
    withClue(s"entry $index: ") {
      expectCurrent(router, page, url, navigationIndex = index)
    }
  }

  /** Goes Back one entry at a time from `fromIndex` down to 0, then Forward to 5, checking that
    * every entry has its own page, URL and index. The guard must allow everything by now.
    */
  private def expectAllEntriesIntact(router: Router[AppPage], spy: HistorySpy, fromIndex: Int): Future[Unit] = {
    spy.reset()
    def step(index: Int, delta: Int, until: Int): Future[Unit] = {
      expectEntry(router, index)
      if (index == until) {
        Future.successful(())
      } else {
        HistoryProbe
          .afterPopStates(1) { if (delta < 0) spy.browserBack() else spy.browserForward() }
          .flatMap(_ => step(index + delta, delta, until))
      }
    }
    step(fromIndex, -1, 0)
      .flatMap(_ => step(0, 1, 5))
      .map(_ => spy.moves shouldBe Nil)
  }

  /** Each asked event is a step from the previous one's page, of the kind its direction says. */
  private def expectChainedEvents(asked: List[NavigationEvent[AppPage]], fromPage: AppPage): Unit = {
    asked.foldLeft(fromPage) { (from, ev) =>
      withClue(s"event $ev: ") {
        ev.fromPage shouldBe from
        ev.toRelativeUrl shouldBe entries(indexOfPage(ev.toPage))._2
        val expectedKind = if (indexOfPage(ev.toPage) < indexOfPage(from)) NavigationKind.Back else NavigationKind.Forward
        ev.kind shouldBe expectedKind
      }
      ev.toPage
    }
  }

  // -- Recording each event --

  /** What we saw in one `popstate`, right after the router handled it.
    *
    * @param browserIndex the entry the browser is on, found by its URL. -1 if it's none of [[entries]].
    * @param stateJson    that entry's `history.state`, as JSON.
    * @param routerPage   the router's current page.
    * @param movesSoFar   how many moves the router asked for so far in the burst.
    */
  private case class Seen(browserIndex: Int, stateJson: String, routerPage: AppPage, movesSoFar: Int)

  /** Runs `burst`, and records every `popstate` until they stop arriving.
    *
    * Our listener is added after the router's (which `makeRouter` adds), so it runs after the
    * router handled the event.
    */
  private def recordBurst(router: Router[AppPage], spy: HistorySpy)(burst: => Unit): Future[List[Seen]] = {
    var seen = List.empty[Seen]
    val handler: js.Function1[dom.PopStateEvent, Unit] = { _ =>
      seen = seen :+ Seen(
        browserIndex = entries.indexWhere { case (_, url) => origin + url == dom.window.location.href },
        stateJson = HistoryProbe.stateJson,
        routerPage = router.currentPageSignal.now(),
        movesSoFar = spy.moves.length
      )
    }
    dom.window.addEventListener("popstate", handler)
    HistoryProbe
      .afterPopStatesSettle()(burst)
      .map { count =>
        dom.window.removeEventListener("popstate", handler)
        seen.length shouldBe count
        seen
      }
      .recover { case err =>
        dom.window.removeEventListener("popstate", handler)
        throw err
      }
  }

  private def stateJsonOf(index: Int): String = {
    js.JSON.stringify(ourState(index, serializePage(entries(index)._1)))
  }

  /** The moves that the router asked for in each event, in order. `moves` is all of the burst's. */
  private def movesByEvent(seen: List[Seen], moves: List[Int]): List[List[Int]] = {
    seen.foldLeft((0, List.empty[List[Int]])) { case ((from, acc), s) =>
      (s.movesSoFar, acc :+ moves.slice(from, s.movesSoFar))
    }._2
  }

  /** In every event, the browser's entry has its own page and index, and the router committed it:
    * the router is on that entry's page, and asked for no move.
    */
  private def expectEachCommitted(seen: List[Seen], moves: List[Int]): Unit = {
    seen.zip(movesByEvent(seen, moves)).zipWithIndex.foreach { case ((s, eventMoves), n) =>
      withClue(s"event $n of $seen: ") {
        s.browserIndex should be >= 0
        s.stateJson shouldBe stateJsonOf(s.browserIndex)
        s.routerPage shouldBe entries(s.browserIndex)._1
        eventMoves shouldBe Nil
      }
    }
  }

  /** In every event, the browser's entry has its own page and index, and the router stayed on the
    * app's entry: if the browser is elsewhere, the router asked for exactly one move, to the app's
    * entry, and if the browser is on the app's entry, it asked for none.
    */
  private def expectEachUndone(seen: List[Seen], moves: List[Int], appIndex: Int): Unit = {
    seen.zip(movesByEvent(seen, moves)).zipWithIndex.foreach { case ((s, eventMoves), n) =>
      withClue(s"event $n of $seen, moves $moves: ") {
        s.browserIndex should be >= 0
        s.stateJson shouldBe stateJsonOf(s.browserIndex)
        s.routerPage shouldBe entries(appIndex)._1
        eventMoves shouldBe (if (s.browserIndex == appIndex) Nil else List(appIndex - s.browserIndex))
      }
    }
  }

  // -- Allowed --

  it("commits every navigation in a burst of 5 Back presses when they are allowed, and keeps every entry intact") {

    // One popstate per Back, each committed right away, so each writes its state into the
    // browser's entry, which is still that event's entry (see `HistoryEventsSpec`).
    var asked = List.empty[NavigationEvent[AppPage]]
    val router = makeRouter(preventNavigation = { ev =>
      asked = asked :+ ev
      EventStream.fromValue(false)
    })
    pushFiveEntries(router)
    asked = Nil

    HistorySpy.useAsync { spy =>
      recordBurst(router, spy) { (1 to 5).foreach(_ => spy.browserBack()) }
        .map { seen =>
          // Pure Back bursts aren't merged: one event per press.
          seen.map(_.browserIndex) shouldBe List(4, 3, 2, 1, 0)
          expectEachCommitted(seen, spy.moves)
          asked shouldBe (4 to 0 by -1).map { index =>
            NavigationEvent[AppPage](entries(index + 1)._1, entries(index)._1, NavigationKind.Back, entries(index)._2)
          }.toList
          spy.moves shouldBe Nil
          expectEntry(router, 0)
        }
        .flatMap(_ => expectAllEntriesIntact(router, spy, fromIndex = 0))
        .map(_ => succeed)
    }
  }

  it("in a burst of 3 Backs where it allows the first two and prevents the third, ends on the second's entry, and keeps every entry intact") {

    var prevent = true
    var asked = List.empty[NavigationEvent[AppPage]]
    val router = makeRouter(preventNavigation = { ev =>
      asked = asked :+ ev
      EventStream.fromValue(prevent && ev.kind == NavigationKind.Back && ev.toPage == SignupPage)
    })
    pushFiveEntries(router)
    asked = Nil

    HistorySpy.useAsync { spy =>
      recordBurst(router, spy) { (1 to 3).foreach(_ => spy.browserBack()) }
        .map { seen =>
          // To 4 and 3, allowed. To 2, prevented, so we undo back to 3.
          seen.map(_.browserIndex) shouldBe List(4, 3, 2, 3)
          expectEachCommitted(seen.take(2), Nil)
          expectEachUndone(seen.drop(2), spy.moves, appIndex = 3)
          asked shouldBe List(
            NavigationEvent[AppPage](TextPage("e"), TextPage("d"), NavigationKind.Back, "/app/test/d"),
            NavigationEvent[AppPage](TextPage("d"), TextPage("c"), NavigationKind.Back, "/app/test/c"),
            NavigationEvent[AppPage](TextPage("c"), SignupPage, NavigationKind.Back, "/signup/test")
          )
          spy.moves shouldBe List(1)
          expectEntry(router, 3)
        }
        .flatMap { _ =>
          prevent = false
          expectAllEntriesIntact(router, spy, fromIndex = 3)
        }
        .map(_ => succeed)
    }
  }

  /** Pushes five entries, then goes Back to index 3 (allowed), so that a burst can go both ways.
    * Mid-history, because Chrome ignores `history.forward()` called on the last entry, even if
    * Backs are queued before it (see `HistoryEventsSpec`).
    */
  private def pushFiveEntriesAndGoBackToThree(router: Router[AppPage], spy: HistorySpy): Future[Unit] = {
    pushFiveEntries(router)
    HistoryProbe.afterPopStates(1) { spy.browserGo(-2) }.map { _ =>
      expectEntry(router, 3)
      ()
    }
  }

  /** Back, Forward, Back, Back, Forward: from 3, that's 2, 3, 2, 1, 2. */
  private def mixedBurst(spy: HistorySpy): Unit = {
    spy.browserBack()
    spy.browserForward()
    spy.browserBack()
    spy.browserBack()
    spy.browserForward()
  }

  it("in a burst of mixed Back and Forward presses that it allows, gets fewer events than presses, commits each, and keeps every entry intact") {

    // The browser merges such a burst into fewer popstates (see `HistoryEventsSpec`). Each one
    // that arrives is a navigation from the page the previous one committed.
    var asked = List.empty[NavigationEvent[AppPage]]
    val router = makeRouter(preventNavigation = { ev =>
      asked = asked :+ ev
      EventStream.fromValue(false)
    })

    HistorySpy.useAsync { spy =>
      pushFiveEntriesAndGoBackToThree(router, spy)
        .flatMap { _ =>
          asked = Nil
          recordBurst(router, spy) { mixedBurst(spy) }
        }
        .map { seen =>
          // Measured in Chrome: 3 events for the 5 presses, the same in every run.
          seen.map(_.browserIndex) shouldBe List(2, 1, 2)
          expectEachCommitted(seen, spy.moves)
          // One guard call per event, each a step from the page the previous one committed.
          asked.map(ev => indexOfPage(ev.toPage)) shouldBe seen.map(_.browserIndex)
          expectChainedEvents(asked, fromPage = TextPage("c"))
          spy.moves shouldBe Nil
          expectEntry(router, 2)
        }
        .flatMap(_ => expectAllEntriesIntact(router, spy, fromIndex = 2))
        .map(_ => succeed)
    }
  }

  // -- Prevented --

  /** A burst where the guard prevents every move away from the app's entry, `appIndex`.
    *
    * Without merging, the browser would send one event per press and one per undo we asked for.
    * It sends fewer: Chrome drops an undo if a press was queued before it (see `HistoryEventsSpec`).
    *
    * `expectedIndexes` and `expectedMoves` are what Chrome did, the same in every run.
    *
    * The guard is asked once per event away from the app's entry, each time about a move from the
    * app's page, of the kind its direction says.
    */
  private def expectPreventedBurst(
    seen: List[Seen],
    moves: List[Int],
    asked: List[NavigationEvent[AppPage]],
    presses: Int,
    appIndex: Int,
    expectedIndexes: List[Int],
    expectedMoves: List[Int]
  ): Unit = {
    withClue(s"seen: $seen, moves: $moves: ") {
      seen.map(_.browserIndex) shouldBe expectedIndexes
      moves shouldBe expectedMoves
      seen.length should be < (presses + moves.length)
    }
    expectEachUndone(seen, moves, appIndex)
    asked shouldBe seen.map(_.browserIndex).filter(_ != appIndex).map { index =>
      val kind = if (index < appIndex) NavigationKind.Back else NavigationKind.Forward
      NavigationEvent[AppPage](entries(appIndex)._1, entries(index)._1, kind, entries(index)._2)
    }
  }

  it("in a burst of 2 Back presses that are all prevented, gets fewer events than moves, undoes each to the app's entry, and keeps every entry intact") {

    // Rapid prevented Backs stress the undo: a later Back's popstate can arrive before an
    // earlier undo's, so recognizing an undo must not rely on ordering. Every undo aims at the
    // app's entry, however far the browser wandered.
    var prevent = false
    var asked = List.empty[NavigationEvent[AppPage]]
    val router = makeRouter(preventNavigation = { ev =>
      asked = asked :+ ev
      EventStream.fromValue(prevent)
    })
    pushFiveEntries(router)
    asked = Nil

    HistorySpy.useAsync { spy =>
      prevent = true
      recordBurst(router, spy) { spy.browserBack(); spy.browserBack() }
        .map { seen =>
          // The second Back drops our first undo, so we undo both Backs with +2.
          expectPreventedBurst(seen, spy.moves, asked, presses = 2, appIndex = 5, expectedIndexes = List(4, 3, 5), expectedMoves = List(1, 2))
          expectEntry(router, 5)
        }
        .flatMap { _ =>
          prevent = false
          expectAllEntriesIntact(router, spy, fromIndex = 5)
        }
        .map(_ => succeed)
    }
  }

  it("in a burst of 3 Back presses that are all prevented, gets fewer events than moves, undoes each to the app's entry, and keeps every entry intact") {

    var prevent = false
    var asked = List.empty[NavigationEvent[AppPage]]
    val router = makeRouter(preventNavigation = { ev =>
      asked = asked :+ ev
      EventStream.fromValue(prevent)
    })
    pushFiveEntries(router)
    asked = Nil

    HistorySpy.useAsync { spy =>
      prevent = true
      recordBurst(router, spy) { spy.browserBack(); spy.browserBack(); spy.browserBack() }
        .map { seen =>
          expectPreventedBurst(seen, spy.moves, asked, presses = 3, appIndex = 5, expectedIndexes = List(4, 3, 2, 3, 5), expectedMoves = List(1, 2, 3, 2))
          expectEntry(router, 5)
        }
        .flatMap { _ =>
          prevent = false
          expectAllEntriesIntact(router, spy, fromIndex = 5)
        }
        .map(_ => succeed)
    }
  }

  it("in a burst of 2 Forward presses that are all prevented, gets fewer events than moves, undoes each to the app's entry, and keeps every entry intact") {

    // Mirror image of the Back burst: the undos go Back.
    var prevent = false
    var asked = List.empty[NavigationEvent[AppPage]]
    val router = makeRouter(preventNavigation = { ev =>
      asked = asked :+ ev
      EventStream.fromValue(prevent)
    })

    HistorySpy.useAsync { spy =>
      pushFiveEntriesAndGoBackToThree(router, spy)
        .flatMap { _ =>
          prevent = true
          asked = Nil
          spy.reset()
          recordBurst(router, spy) { spy.browserForward(); spy.browserForward() }
        }
        .map { seen =>
          expectPreventedBurst(seen, spy.moves, asked, presses = 2, appIndex = 3, expectedIndexes = List(4, 5, 3), expectedMoves = List(-1, -2))
          expectEntry(router, 3)
        }
        .flatMap { _ =>
          prevent = false
          expectAllEntriesIntact(router, spy, fromIndex = 3)
        }
        .map(_ => succeed)
    }
  }

  it("in a burst of mixed Back and Forward presses that are all prevented, gets fewer events than moves, undoes each to the app's entry, and keeps every entry intact") {

    var prevent = false
    var asked = List.empty[NavigationEvent[AppPage]]
    val router = makeRouter(preventNavigation = { ev =>
      asked = asked :+ ev
      EventStream.fromValue(prevent)
    })

    HistorySpy.useAsync { spy =>
      pushFiveEntriesAndGoBackToThree(router, spy)
        .flatMap { _ =>
          asked = Nil
          spy.reset()
          prevent = true
          recordBurst(router, spy) { mixedBurst(spy) }
        }
        .map { seen =>
          expectPreventedBurst(seen, spy.moves, asked, presses = 5, appIndex = 3, expectedIndexes = List(2, 1, 2, 3, 5, 3), expectedMoves = List(1, 2, 1, -2))
          expectEntry(router, 3)
        }
        .flatMap { _ =>
          prevent = false
          expectAllEntriesIntact(router, spy, fromIndex = 3)
        }
        .map(_ => succeed)
    }
  }
}
