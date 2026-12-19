# Waypoint browser tests

## How the tests run

- Scala.js tests (scalatest), run in headless Chrome through a Selenium JS env. See `jsEnv` in
  `build.sbt` and `project/Selenium.scala`. The Selenium env itself is vendored in
  `vendor/scala-js-env-selenium`.
- The test bundle is served over `http://localhost:<random port>` by a small file server, not from
  `file://`, because Chrome refuses `pushState` / `replaceState` on `file://` pages.
- The Selenium env generates one bare HTML page, `<number>scalajsRun.html`. It's just a `<body>`
  with `<script>` tags: its setup script, then the test bundle. The test runner itself (scalatest)
  runs inside that page, and talks to sbt through a JS object that the Selenium env checks every
  100 ms.
- All specs run one after another (`Test / parallelExecution := false`), in that one page. So they
  share one `window`, one `document`, and one session history.
- Run: `sbt "+waypointJS/test"` (Scala 3 and 2.13). One spec:
  `sbt "waypointJS/testOnly com.raquo.waypoint.RouterSpec"`.

## Kinds of specs

- **Route specs** (`StaticRouteSpec`, `DynamicRouteSpec`, `BasePathSpec`,
  `ContextRouteBuilderSpec`, ...): sync. They push entries, but don't depend on the history.
- **History specs** extend `fixtures/FreshHistorySpec` (async): `RouterSpec`, and the browser
  navigation specs in `browser/` (`BrowserNavigationSpec` is their base, with docs on why they
  test with the real browser).
  - Browser-initiated navigation (`history.back()` etc.) is async: the router hears about it in a
    `popstate` event on a later task, so these tests wait for it with `HistoryProbe`.
  - Router-initiated navigation (`router.pushState`) is sync, so `RouterSpec`'s test bodies are
    sync. It's async only because the history reset is.

## History reset before each test

`fixtures/HistoryReset` resets the session history before each test of a `FreshHistorySpec`:

- Index 0, the spare: usually the entry the test page was loaded on.
- Index 1, the anchor: every test starts here, with the same URL and `history.state`.
- The test's first push (e.g. `makeRouter`) drops any entries left over after the anchor.

Why:

- **Chrome keeps at most 50 history entries.** Past that, a push drops the oldest entry, and
  `history.length` stays at 50. Without the reset, `history.length` checks would depend on which
  specs ran before, and fail (or pass when they shouldn't) once 50 is reached.
- **Before index 0 there's the browser's blank start page**, on another origin. Going back there
  unloads the test page and kills the test runner: the whole run crashes with an unclear
  `RunTerminatedException`. That's why the anchor is at index 1: a stray step back lands on the
  spare entry instead.
- The History API can't tell how far back our own entries go, so the reset uses the Navigation API
  (`navigation.currentEntry.index`), which only counts entries of our own origin. Chrome has it;
  the tests are Chrome-only anyway.

The reset fails the test with a `HistoryResetException` if it can't go back, if a second
`popstate` arrives (e.g. a router from an earlier test is still alive), or if it doesn't end up on
the anchor.

## Rules for tests

- **Every router must be owned by an owner that gets killed.** Use `testOwner` or `newOwner()`
  (`PerTestOwner`, killed after each test), or `PerSuiteOwner` (killed after the spec). A router
  left alive keeps handling `popstate` events in later tests, and can move the browser.
- **Don't reload the page or leave it** (`location.reload()`, `history.go(0)`, assigning
  `location.href`, going back past the anchor): it kills the test runner mid-run.
- **Wait for exactly the `popstate` events you expect**, with `HistoryProbe.afterPopStates(n)`. It
  also fails if an extra one arrives. For bursts of traversals, where the browser may merge them,
  use `afterPopStatesSettle`.
- `HistorySpy` records the moves the router makes (`back` / `forward` / `go`). Use its
  `browserBack` / `browserForward` / `browserGo` for the test's own moves, so they aren't recorded.
- Assert on `history.length` only as a difference within one test, never as an absolute value.
  - **After a `pushState` or hash change cancels a `history.go` that's on its way, Chrome's
    `history.length` is stale:** it shows the count from before the push / hash change, until the
    next Back / Forward. The entries themselves are right. So check the length only after a Back
    / Forward (see `HistoryEventsSpec`).
- **Airstream's unhandled errors fail the test**, unless the test takes them with
  `takeUnhandledErrors()` and checks them. `FreshHistorySpec` collects them for every test.

## Limitations

- **No real page reloads** (see above). `AppRouterFixture.reloadRouter` simulates one: a new router
  on the current history entry. Its doc lists what that does and doesn't cover. Most importantly,
  it doesn't test that after a real reload, Back / Forward to earlier entries fires `popstate` in
  the reloaded page. That was checked by hand in Chromium only.
- **Chrome only.** Firefox and Safari aren't tested.
- **No real Back button.** Tests call `history.back()` etc. Chrome's Back button behaves a bit
  differently, e.g. it can skip entries that were added without a user action.
- **Chrome's history rate limit is off.** Chrome normally drops history changes past about 10 per
  second, and the tests make many more. `--disable-ipc-flooding-protection` in
  `project/Selenium.scala` turns that off.
- **Globals persist between tests:** `document.title`, window event listeners, Airstream's
  unhandled error callbacks. `FreshHistorySpec` restores the title and the error callbacks after
  every test, even if it fails. Tests that change any other global must restore it themselves.
