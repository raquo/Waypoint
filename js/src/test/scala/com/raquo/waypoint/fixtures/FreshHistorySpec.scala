package com.raquo.waypoint.fixtures

import org.scalatest.{Failed, FutureOutcome}
import org.scalatest.funspec.AsyncFunSpec

import scala.concurrent.{ExecutionContext, Future}
import scala.util.{Failure, Success}

/** Base for specs that depend on the browser history being in a known state, e.g. because they
  * check `HistoryProbe.length`, or go Back / Forward.
  *
  * Before each test, it resets the session history with [[HistoryReset.rewind]], so every test
  * starts on the same entry (the anchor), no matter which specs ran before it.
  *
  * The specs are async because the rewind is: the browser goes back on a later task of its event
  * loop. Test bodies that don't wait for anything can stay synchronous and return their last
  * assertion.
  *
  * Order of events for each test: `beforeEach`, then the rewind, then the test, then `afterEach`
  * (which kills the test's routers, see [[PerTestOwner]]), once the test's Future completes.
  * So no router from the previous test is alive during the rewind.
  */
abstract class FreshHistorySpec
extends AsyncFunSpec
with AppRouterFixture {

  // The default `Serial` execution context expects Futures to resolve synchronously through
  // scalatest's own pumping; it can't wait on a real DOM event delivered later by the browser's
  // actual event loop, so we swap in a genuine one.
  override implicit val executionContext: ExecutionContext =
    scala.scalajs.concurrent.JSExecutionContext.queue

  override def withFixture(test: NoArgAsyncTest): FutureOutcome = {
    new FutureOutcome(
      HistoryReset.rewind().transformWith {
        case Success(_) =>
          super.withFixture(test).toFuture
        case Failure(err) =>
          // Report the test as failed, without running it.
          Future.successful(Failed(err))
      }
    )
  }
}
