package com.raquo.waypoint.browser

import com.raquo.waypoint.fixtures.FreshHistorySpec

/** Tests of browser-initiated navigation — the browser's own Back / Forward, and hash changes —
  * driven through the real browser APIs, against the real session history of the Selenium-driven
  * browser that runs this suite (see `jsEnv` in build.sbt).
  *
  * Why these tests are async, and why they live apart from [[com.raquo.waypoint.RouterSpec]]: a
  * browser-initiated navigation happens *before* the router hears about it, and the router hears
  * about it through a `popstate` event delivered on a later task of the browser's event loop. So a
  * test can not assert anything on the line after `history.back()` — it has to wait for the event
  * to land.
  *
  * That round trip is also the part of the feature most worth testing for real. The router
  * undoes a prevented Back by moving the browser back to the committed entry and recognizing the
  * resulting `popstate` as its own, so the assertions in these tests only mean something if that
  * traversal really moves the browser, really fires a `popstate`, and really lands on the entry the
  * router expects. Feeding the router synthetic `PopStateEvent`s would verify that it asked to
  * move, but not that moving achieves anything.
  *
  * The tests are split by topic into the subclasses in this package.
  *
  * Every test starts from the same browser history, see [[FreshHistorySpec]].
  */
abstract class BrowserNavigationSpec extends FreshHistorySpec
