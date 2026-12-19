package com.raquo.waypoint.fixtures

import com.raquo.airstream.core.AirstreamError
import org.scalajs.dom
import org.scalatest.{Failed, FutureOutcome, OutcomeOf}
import org.scalatest.funspec.AsyncFunSpec

import scala.collection.mutable
import scala.concurrent.{ExecutionContext, Future}
import scala.scalajs.js
import scala.util.{Failure, Success, Try}

/** Base for specs that depend on the browser history being in a known state, e.g. because they
  * check `HistoryProbe.length`, or go Back / Forward.
  *
  * Before each test, it resets the session history with [[HistoryReset.rewind]], so every test
  * starts on the same entry (the anchor), no matter which specs ran before it.
  *
  * Every test also:
  *  - collects Airstream's unhandled errors instead of printing them, and fails if it ends with
  *    errors that it didn't take, see [[takeUnhandledErrors]];
  *  - gets back the `document.title` it started with when it ends.
  * Both happen even if the test fails, so the next test starts clean.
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

  /** Airstream's unhandled errors that were reported during the current test, and that the test
    * didn't take yet.
    */
  private val unhandledErrors = mutable.Buffer[Throwable]()

  private val collectUnhandledError: Throwable => Unit = { err =>
    unhandledErrors += err
    ()
  }

  /** Returns Airstream's unhandled errors that were reported since the test started, or since the
    * last call, and forgets them.
    *
    * A test fails if it ends with errors that it didn't take. So a test that expects errors must
    * take them and check them, and every other test checks that there were none.
    */
  protected def takeUnhandledErrors(): List[Throwable] = {
    val errors = unhandledErrors.toList
    unhandledErrors.clear()
    errors
  }

  /** Makes `history.<methodName>` throw while `body` runs, as e.g. Safari does after 100 calls
    * in 10 seconds. Restores the browser's own method afterwards, even if `body` fails.
    */
  protected def withThrowingHistoryMethod[A](methodName: String)(body: => A): A = {
    breakHistoryMethod(methodName)
    try {
      body
    } finally {
      restoreHistoryMethod(methodName)
    }
  }

  /** Like [[withThrowingHistoryMethod]], until the Future that `body` returns completes. */
  protected def withThrowingHistoryMethodAsync[A](methodName: String)(body: => Future[A]): Future[A] = {
    breakHistoryMethod(methodName)
    Try(body) match {
      case Success(future) =>
        future.transform { result =>
          restoreHistoryMethod(methodName)
          result
        }
      case Failure(err) =>
        restoreHistoryMethod(methodName)
        Future.failed(err)
    }
  }

  private def breakHistoryMethod(methodName: String): Unit = {
    // A JS object, so this cast to js.Dynamic is safe: it's not checked, and we only set and
    // delete one property on it.
    val history = dom.window.history.asInstanceOf[js.Dynamic]
    history.updateDynamic(methodName)((_: js.Any, _: js.Any, _: js.Any) =>
      throw new Exception(s"Test $methodName failed")
    )
  }

  private def restoreHistoryMethod(methodName: String): Unit = {
    // Removes our own property, so the method from History.prototype is used again.
    js.special.delete(dom.window.history.asInstanceOf[js.Dynamic], methodName)
  }

  override def withFixture(test: NoArgAsyncTest): FutureOutcome = {
    new FutureOutcome(
      HistoryReset.rewind().transformWith {
        case Success(_) =>
          // We start collecting after the rewind, so that only this test's errors count.
          unhandledErrors.clear()
          AirstreamError.registerUnhandledErrorCallback(collectUnhandledError)
          AirstreamError.unregisterUnhandledErrorCallback(AirstreamError.consoleErrorCallback)
          val titleBefore = dom.document.title

          // If the test body throws before it returns its Future (e.g. an assertion fails
          // before the test's first wait), report that as this test's outcome. Otherwise it
          // fails this Future, and scalatest aborts the whole spec instead.
          val outcomeFuture = Try(super.withFixture(test).toFuture) match {
            case Success(future) =>
              future
            case Failure(err) =>
              Future.successful(OutcomeOf.outcomeOf(throw err))
          }

          outcomeFuture.transform { outcomeTry =>
            dom.document.title = titleBefore
            AirstreamError.registerUnhandledErrorCallback(AirstreamError.consoleErrorCallback)
            AirstreamError.unregisterUnhandledErrorCallback(collectUnhandledError)
            val leftoverErrors = takeUnhandledErrors()
            outcomeTry.map { outcome =>
              if (outcome.isSucceeded && leftoverErrors.nonEmpty) {
                Failed(new Exception(
                  s"Airstream reported ${leftoverErrors.size} unhandled error(s) that the test didn't take: " +
                    leftoverErrors.mkString("; "),
                  leftoverErrors.head
                ))
              } else {
                // If the test failed anyway, we print the errors, they may explain the failure.
                leftoverErrors.foreach(AirstreamError.consoleErrorCallback)
                outcome
              }
            }
          }
        case Failure(err) =>
          // Report the test as failed, without running it.
          Future.successful(Failed(err))
      }
    )
  }
}
