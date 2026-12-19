package com.raquo.waypoint.browser

import com.raquo.waypoint.fixtures.HistoryProbe
import org.scalajs.dom

import scala.concurrent.{Future, Promise}
import scala.scalajs.js

/** What Waypoint relies on about the browser's History API, checked without a router, on plain
  * entries that we push here.
  *
  * The router writes our state into the browser's entry with `replaceState`, which can only write
  * the entry the browser is on now. Those writes are correct only if, during a `popstate`, the
  * browser is still on that event's entry. These tests pin that down: in every `popstate`,
  * `history.state` and the URL are the event's entry, even if the user presses Back / Forward
  * several times quickly, and even if our handler is slow. Per the HTML spec, the browser updates
  * `history.state` and fires `popstate` in one step, and applies the next traversal in a later step.
  *
  * They also pin down that the browser merges a burst of mixed Back and Forward calls: it sends
  * fewer `popstate` events than there were calls, so the router must not count on hearing about
  * every entry the browser passed. A burst of only Backs, or only Forwards, isn't merged. And a
  * `history.go` called in a `popstate` handler (like the router's undo) is dropped if a Back was
  * queued before it.
  *
  * Where a test checks exact event lists, they're what Chrome did, the same in every run.
  *
  * Chrome only, and with `history.back()` / `history.forward()` from script, not the real Back
  * button. See `js/src/test/CLAUDE.md`.
  */
class HistoryEventsSpec extends BrowserNavigationSpec {

  /** What we saw in one `popstate`. Each field is the JSON of a state, or a path. */
  private case class Seen(eventState: String, currentState: String, path: String)

  private def stateJson(i: Int): String = s"""{"i":$i}"""

  private def writtenStateJson(i: Int): String = s"""{"i":$i,"written":true}"""

  private def path(i: Int): String = s"/history-events/$i"

  /** Pushes entries 0 until `count`, each with state `{i}` and URL [[path]]. The browser ends up
    * on the last one.
    */
  private def pushEntries(count: Int): Unit = {
    (0 until count).foreach { i =>
      dom.window.history.pushState(js.Dynamic.literal(i = i), "", path(i))
    }
  }

  private def currentStateJson: String = js.JSON.stringify(dom.window.history.state)

  private def currentPath: String = dom.window.location.pathname

  private def busyWait(ms: Double): Unit = {
    val start = js.Date.now()
    while (js.Date.now() - start < ms) {}
  }

  /** Runs `moves` (all in one task), and records every `popstate` until they stop arriving.
    *
    * @param duringEvent runs in each `popstate` handler, after we record the event.
    */
  private def recordBurst(duringEvent: dom.PopStateEvent => Unit = _ => ())(moves: => Unit): Future[List[Seen]] = {
    var seen = List.empty[Seen]
    val handler: js.Function1[dom.PopStateEvent, Unit] = { ev =>
      seen = seen :+ Seen(js.JSON.stringify(ev.state), currentStateJson, currentPath)
      duringEvent(ev)
    }
    dom.window.addEventListener("popstate", handler)
    HistoryProbe
      .afterPopStatesSettle()(moves)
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

  /** The event for entry `i`, with the browser on that entry. */
  private def seenOn(i: Int): Seen = Seen(stateJson(i), stateJson(i), path(i))

  /** The entry whose state this is: written by [[writeInEachEvent]] or not. */
  private def entryOf(stateJsonStr: String): Option[Int] = {
    (0 until 9).find(i => stateJsonStr == stateJson(i) || stateJsonStr == writtenStateJson(i))
  }

  /** Like the router when it commits a Back / Forward right away: writes the event's entry
    * number into the browser's entry, with `written: true`.
    */
  private def writeInEachEvent(ev: dom.PopStateEvent): Unit = {
    val i = js.JSON.parse(js.JSON.stringify(ev.state)).selectDynamic("i")
    dom.window.history.replaceState(js.Dynamic.literal(i = i, written = true), "", currentPath)
  }

  /** Every event was seen while the browser was on that event's entry. */
  private def expectEachOnItsEntry(seen: List[Seen]): Unit = {
    seen.foreach { s =>
      withClue(s"in the popstate for ${s.eventState}: ") {
        s.currentState shouldBe s.eventState
        // The URL is the event's entry too. Its state says which entry that is.
        entryOf(s.eventState).map(path) shouldBe Some(s.path)
      }
    }
  }

  /** Goes Back one entry at a time, and checks each entry's state and URL, starting with the
    * current one. `expected` is a list of (state JSON, entry number), from the current entry back.
    */
  private def walkBack(expected: List[(String, Int)]): Future[Unit] = {
    expected match {
      case Nil =>
        Future.successful(())
      case (expectedState, i) :: rest =>
        withClue(s"entry $i: ") {
          currentStateJson shouldBe expectedState
          currentPath shouldBe path(i)
        }
        if (rest.isEmpty) {
          Future.successful(())
        } else {
          HistoryProbe.afterPopStates(1) { dom.window.history.back() }.flatMap(_ => walkBack(rest))
        }
    }
  }

  // -- Back / Forward bursts --

  List(2, 3, 5).foreach { backs =>
    it(s"in a burst of $backs Backs, sends one popstate per Back, each while on that event's entry") {
      pushEntries(9)
      recordBurst() {
        (1 to backs).foreach(_ => dom.window.history.back())
      }.map { seen =>
        seen shouldBe (1 to backs).map(n => seenOn(8 - n)).toList
        currentStateJson shouldBe stateJson(8 - backs)
        currentPath shouldBe path(8 - backs)
      }
    }
  }

  it("in a burst of 3 Forwards, sends one popstate per Forward, each while on that event's entry") {
    pushEntries(9)
    HistoryProbe
      .afterPopStates(1) { dom.window.history.go(-4) } // to entry 4
      .flatMap { _ =>
        recordBurst() {
          (1 to 3).foreach(_ => dom.window.history.forward())
        }
      }
      .map { seen =>
        seen shouldBe List(seenOn(5), seenOn(6), seenOn(7))
        currentStateJson shouldBe stateJson(7)
      }
  }

  it("in a burst of 3 Backs with a slow popstate handler, applies the next Back only after the handler returns") {
    // Each handler keeps the thread busy for 100 ms, while the next Backs are queued. The browser
    // stays on the event's entry for the whole handler: before the wait (`seen`), and after it.
    pushEntries(9)
    var afterWait = List.empty[String]
    recordBurst(duringEvent = { _ =>
      busyWait(100)
      afterWait = afterWait :+ currentStateJson
    }) {
      (1 to 3).foreach(_ => dom.window.history.back())
    }.map { seen =>
      seen shouldBe List(seenOn(7), seenOn(6), seenOn(5))
      afterWait shouldBe List(stateJson(7), stateJson(6), stateJson(5))
    }
  }

  it("ignores a Forward called on the last entry, even if Backs are queued before it in the same task") {
    // Each call is checked against the entry the browser is on when it's called, not where the
    // queued moves before it will take the browser. So tests that mix Back and Forward in one
    // task start mid-history.
    pushEntries(9)
    recordBurst() {
      dom.window.history.back()
      dom.window.history.forward() // ignored: the browser is still on the last entry
      dom.window.history.back()
    }.map { seen =>
      seen shouldBe List(seenOn(7), seenOn(6))
      currentStateJson shouldBe stateJson(6)
    }
  }

  // -- Writing while a traversal is on its way --

  /** Runs `action`, and records every `popstate` for `ms`. For when we expect no events, which
    * `afterPopStatesSettle` can't wait for.
    */
  private def recordFor(ms: Double)(action: => Unit): Future[List[Seen]] = {
    var seen = List.empty[Seen]
    val handler: js.Function1[dom.PopStateEvent, Unit] = { ev =>
      seen = seen :+ Seen(js.JSON.stringify(ev.state), currentStateJson, currentPath)
    }
    dom.window.addEventListener("popstate", handler)
    val promise = Promise[List[Seen]]()
    try {
      action
    } catch {
      case err: Throwable =>
        dom.window.removeEventListener("popstate", handler)
        throw err
    }
    js.timers.setTimeout(ms) {
      dom.window.removeEventListener("popstate", handler)
      promise.success(seen)
    }
    promise.future
  }

  it("a pushState while a history.go is on its way cancels the go: no popstate, and the browser stays on the pushed entry") {
    // Like the router undoing a prevented Back (the browser is on 3, the app on 4), and pushing
    // before the undo lands. That's why the router waits for its undo before it pushes.
    pushEntries(5)
    var lengthBefore = 0
    HistoryProbe
      .afterPopStates(1) { dom.window.history.back() } // to entry 3
      .flatMap { _ =>
        lengthBefore = dom.window.history.length
        recordFor(500) {
          dom.window.history.go(1)
          dom.window.history.pushState(js.Dynamic.literal(i = 99), "", path(99))
        }.map { seen =>
          seen shouldBe Nil
          currentStateJson shouldBe stateJson(99)
          currentPath shouldBe path(99)
          ()
        }
      }
      .flatMap { _ =>
        // Back from the pushed entry is entry 3, so the go never moved the browser. We check
        // `history.length` only after this Back: until then, Chrome shows a stale count (see the
        // hash change test below). The push went after entry 3, so it replaced entry 4.
        HistoryProbe.afterPopStates(1) { dom.window.history.back() }.map { _ =>
          currentStateJson shouldBe stateJson(3)
          dom.window.history.length shouldBe lengthBefore
          ()
        }
      }
      .flatMap { _ =>
        walkBack(List(stateJson(3) -> 3, stateJson(2) -> 2))
      }
      .map(_ => succeed)
  }

  it("a hash change while a history.go is on its way cancels the go: one popstate, for the hash change") {
    // Like the router undoing a prevented Back (the browser is on 2, the app on 4), and the user
    // clicking a `#link` before the undo lands. The hash change entry replaces entries 3 and 4,
    // so the go's target is gone.
    pushEntries(5)
    var lengthBefore = 0
    HistoryProbe
      .afterPopStates(1) { dom.window.history.go(-2) } // to entry 2
      .flatMap { _ =>
        lengthBefore = dom.window.history.length
        recordFor(500) {
          dom.window.history.go(2)
          dom.window.location.hash = "#section"
        }.map { seen =>
          seen shouldBe List(Seen("null", "null", path(2)))
          currentStateJson shouldBe "null"
          currentPath shouldBe path(2)
          dom.window.location.hash shouldBe "#section"
          // Chrome's `history.length` is stale now: it changes at the hash change, then the
          // cancelled go puts back the count from before it. The entries are right (see below),
          // and the next Back / Forward corrects the count. The router doesn't read
          // `history.length`. (Measured: the same after a `pushState`, whether the real count
          // went up, down, or stayed the same.)
          dom.window.history.length shouldBe lengthBefore
          ()
        }
      }
      .flatMap { _ =>
        // The hash change entry replaced entries 3 and 4: there's nothing to go Forward to.
        recordFor(500) { dom.window.history.forward() }.map { seen =>
          seen shouldBe Nil
          currentStateJson shouldBe "null"
          dom.window.location.hash shouldBe "#section"
          ()
        }
      }
      .flatMap { _ =>
        // Back from the hash change entry is entry 2, so the go never moved the browser. After
        // that Back, the count is right: one entry less than before (two deleted, one added).
        HistoryProbe.afterPopStates(1) { dom.window.history.back() }.map { _ =>
          dom.window.history.length shouldBe lengthBefore - 1
          ()
        }
      }
      .flatMap { _ =>
        walkBack(List(stateJson(2) -> 2, stateJson(1) -> 1, stateJson(0) -> 0))
      }
      .map(_ => succeed)
  }

  it("a replaceState while a history.go is on its way writes the entry the browser is leaving, and the go still lands") {
    // Like the router undoing a prevented Back (the browser is on 3, the app on 4), and replacing
    // before the undo lands: the replace would write entry 3, not the app's entry. That's why
    // the router waits for its undo before it replaces too.
    pushEntries(5)
    HistoryProbe
      .afterPopStates(1) { dom.window.history.back() } // to entry 3
      .flatMap { _ =>
        var afterReplace = ("", "")
        recordBurst() {
          dom.window.history.go(1)
          dom.window.history.replaceState(js.Dynamic.literal(i = 98), "", path(98))
          afterReplace = (currentStateJson, currentPath)
        }.map((afterReplace, _))
      }
      .flatMap { case (afterReplace, seen) =>
        // Written right away, into the entry the browser was on: entry 3.
        afterReplace shouldBe (stateJson(98), path(98))
        seen shouldBe List(seenOn(4))
        // Entry 4 is as it was, and entry 3 has the replaced state and URL.
        walkBack(List(stateJson(4) -> 4, stateJson(98) -> 98, stateJson(2) -> 2))
      }
      .map(_ => succeed)
  }

  // -- Writing in popstate --

  it("in a burst of 3 Backs, a replaceState in each popstate handler writes that event's entry, and no other") {
    // That's what the router does when it commits a Back / Forward right away.
    pushEntries(9)
    recordBurst(duringEvent = writeInEachEvent) {
      (1 to 3).foreach(_ => dom.window.history.back())
    }.flatMap { seen =>
      seen shouldBe List(seenOn(7), seenOn(6), seenOn(5))
      // The browser is on entry 5. Entries 5, 6 and 7 have the state written in their own event.
      // Entry 8 was never in an event, and the entries before 5 were not visited.
      HistoryProbe
        .afterPopStates(3) {
          dom.window.history.forward()
          dom.window.history.forward()
          dom.window.history.forward()
        }
        .flatMap { _ =>
          walkBack(List(
            stateJson(8) -> 8,
            writtenStateJson(7) -> 7,
            writtenStateJson(6) -> 6,
            writtenStateJson(5) -> 5,
            stateJson(4) -> 4,
            stateJson(3) -> 3
          ))
        }
    }.map(_ => succeed)
  }

  it("drops a history.go called in a popstate handler if a Back was queued before it") {
    // Like the router undoing a prevented Back while the user's next Back is on its way. The
    // router relies on this: once the next popstate arrives, no undo of ours is still on its way.
    pushEntries(9)
    var goCalls = 0
    recordBurst(duringEvent = { _ =>
      if (goCalls == 0) {
        goCalls += 1
        dom.window.history.go(1)
      }
    }) {
      dom.window.history.back()
      dom.window.history.back()
    }.map { seen =>
      // The second Back went from 7 to 6, and the go never moved the browser.
      seen shouldBe List(seenOn(7), seenOn(6))
      goCalls shouldBe 1
      currentStateJson shouldBe stateJson(6)
      currentPath shouldBe path(6)
    }
  }

  // -- Merging --

  it("in a burst of mixed Backs and Forwards, sends fewer popstates than moves, each while on that event's entry") {
    pushEntries(9)
    HistoryProbe
      .afterPopStates(1) { dom.window.history.go(-4) } // to entry 4
      .flatMap { _ =>
        recordBurst() {
          dom.window.history.back() // 3
          dom.window.history.forward() // 4
          dom.window.history.back() // 3
          dom.window.history.back() // 2
          dom.window.history.forward() // 3
        }
      }
      .map { seen =>
        // The browser ends up where the five moves add up to, but it doesn't tell us about every
        // entry it passed: 3 events for 5 moves.
        seen shouldBe List(seenOn(3), seenOn(2), seenOn(3))
        currentStateJson shouldBe stateJson(3)
        currentPath shouldBe path(3)
      }
  }

  it("in a burst of mixed Backs and Forwards, a replaceState in each popstate handler writes only the entries it got events for") {
    // Merged or not, each event's write lands in that event's entry. Entries that the browser
    // passed without an event keep their state, and so does every other entry.
    pushEntries(9)
    HistoryProbe
      .afterPopStates(1) { dom.window.history.go(-4) } // to entry 4
      .flatMap { _ =>
        recordBurst(duringEvent = writeInEachEvent) {
          dom.window.history.back() // 3
          dom.window.history.forward() // 4
          dom.window.history.back() // 3
          dom.window.history.back() // 2
          dom.window.history.forward() // 3
        }
      }
      .flatMap { seen =>
        // The same 3 events as without the writes. Each event saw its own entry, as written in
        // that event's handler, so `expectEachOnItsEntry` compares the written states.
        expectEachOnItsEntry(seen)
        seen.map(s => entryOf(s.eventState)) shouldBe List(Some(3), Some(2), Some(3))
        val eventEntries = Set(3, 2)
        currentPath shouldBe path(3)
        // From 3, go to the last entry, then check every entry on the way back to the first.
        HistoryProbe
          .afterPopStates(5) { (1 to 5).foreach(_ => dom.window.history.forward()) }
          .flatMap { _ =>
            walkBack((8 to 0 by -1).toList.map { i =>
              (if (eventEntries.contains(i)) writtenStateJson(i) else stateJson(i)) -> i
            })
          }
      }
      .map(_ => succeed)
  }
}
