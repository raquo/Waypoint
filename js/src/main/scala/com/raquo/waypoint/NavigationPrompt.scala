package com.raquo.waypoint

import com.raquo.laminar.api.L._

import scala.collection.mutable
import scala.util.Try

/** Asks the user to confirm a navigation in your own dialog. Use one instance, next to your Router.
  *
  * {{{
  *   val prompt = new NavigationPrompt[Page, String]
  *
  *   val router = new Router[Page](
  *     ...,
  *     preventNavigation = nav =>
  *       if (hasUnsavedChanges) prompt.ask(nav, "Discard unsaved changes?")
  *       else EventStream.fromValue(false)
  *   )
  *
  *   // At the root of your app:
  *   child.maybe <-- prompt.signal.mapSome { request =>
  *     div(
  *       request.data,
  *       button("Stay", onClick --> { _ => request.prevent() }),
  *       button("Leave", onClick --> { _ => request.allow() })
  *     )
  *   }
  * }}}
  *
  * See "Confirmation Dialogs" in the README.
  *
  * @tparam Data any data your dialog needs in addition to the [[NavigationEvent]],
  *              e.g. the message to show. Use Unit if you need none.
  */
final class NavigationPrompt[Page, Data] {

  private val requestVar: Var[Option[NavigationPrompt.Request[Page, Data]]] = Var(None)

  /** The request that the dialog shows, if any. You render it.
    *
    * When a navigation replaces another, and you ask about both, this goes from the old request
    * straight to the new one, without `None` in between.
    */
  val signal: StrictSignal[Option[NavigationPrompt.Request[Page, Data]]] = {
    // `Request` doesn't override `equals`, so this compares requests by reference. It skips the
    // update that closes a request that the next one already replaced.
    requestVar.signal.distinct
  }

  /** Call this in `preventNavigation`. The dialog opens when the Router starts waiting for
    * this answer, and closes when the user answers, or when another navigation replaces this one.
    *
    * @return the answer for `preventNavigation`
    */
  def ask(nav: NavigationEvent[Page], data: Data): EventStream[Boolean] = {
    NavigationPrompt.ask { answer =>
      val request = new NavigationPrompt.Request(nav, data, answer)
      requestVar.set(Some(request))
      // Close only this request's dialog: the next one may already be open.
      () => NavigationPrompt.closeOrDefer {
        () => requestVar.update(_.filterNot(_ eq request))
      }
    }
  }

  /** Same as `ask(nav, ())`, for a `NavigationPrompt[Page, Unit]`. */
  def ask(nav: NavigationEvent[Page])(implicit ev: Unit <:< Data): EventStream[Boolean] = {
    ask(nav, ev(()))
  }
}

object NavigationPrompt {

  // -- Types --

  /** A navigation waiting for the user's answer: what the dialog shows, and the methods to answer it. */
  final class Request[Page, Data] private[NavigationPrompt] (
    val nav: NavigationEvent[Page],
    val data: Data,
    answer: Answer
  ) {

    /** False once the user answered, or another navigation replaced this one.
      * After that, further answering does nothing.
      */
    def isLive: Boolean = answer.isLive

    /** Tell the router to stay on the current page. */
    def prevent(): Unit = answer.prevent()

    /** Allow the router to leave the current page. */
    def allow(): Unit = answer.allow()

    /** @param prevent true to stay on the current page, false to allow us to leave it */
    def resolve(prevent: Boolean): Unit = answer.resolve(prevent)
  }

  /** Answers one navigation, for the lower-level [[NavigationPrompt.ask]]. */
  final class Answer private[NavigationPrompt] (fireValue: Boolean => Unit) {

    private var _isLive: Boolean = true

    /** None until `openF` returns. */
    private var closeFOpt: Option[() => Unit] = None

    /** False once the user answered, or another navigation replaced this one.
      * Then answering does nothing.
      */
    def isLive: Boolean = _isLive

    /** Tell the router to stay on the current page. */
    def prevent(): Unit = resolve(prevent = true)

    /** Allow the router to leave the current page. */
    def allow(): Unit = resolve(prevent = false)

    /** Closes the prompt, then answers.
      *
      * @param prevent true to stay on the current page, false to allow us to leave it
      */
    def resolve(prevent: Boolean): Unit = {
      if (_isLive) {
        close()
        fireValue(prevent)
      }
    }

    /** Called with what `openF` returned. `openF` needs this answer before it can return
      * `closeF`, so we only get `closeF` now. If `openF` already answered, the prompt should
      * be closed, so we close it now.
      */
    private[NavigationPrompt] def setCloseF(closeF: () => Unit): Unit = {
      if (_isLive) {
        closeFOpt = Some(closeF)
      } else {
        runCloseF(closeF)
      }
    }

    private[NavigationPrompt] def close(): Unit = {
      if (_isLive) {
        _isLive = false
        closeFOpt.foreach(runCloseF)
        closeFOpt = None
      }
    }
  }

  // -- Logic --

  /** Lower-level than `new NavigationPrompt`, for a dialog whose state you keep yourself.
    *
    * {{{
    *   preventNavigation = nav => NavigationPrompt.ask { answer =>
    *     dialogVar.set(Some(answer)) // open your dialog
    *     () => dialogVar.update(_.filterNot(_ eq answer)) // close it
    *   }
    * }}}
    *
    * Calls `openF` when the Router starts waiting for the answer. The function it returns is
    * called once: when the user answers (before the Router acts on the answer), or when another
    * navigation replaces this one.
    *
    * See "Confirmation Dialogs" in the README.
    */
  def ask(openF: Answer => (() => Unit)): EventStream[Boolean] = {
    var currentAnswer: Option[Answer] = None
    EventStream.fromCustomSource[Boolean](
      start = (fireValue, _, _, _) => {
        val answer = new Answer(fireValue)
        currentAnswer = Some(answer)
        // If `openF` throws, Airstream emits the error, and the Router allows the navigation.
        answer.setCloseF(openF(answer))
      },
      stop = _ => {
        currentAnswer.foreach(_.close())
        currentAnswer = None
      }
    )
  }

  // -- Router integration --

  /** True while the Router may replace a pending navigation, see [[deferClosesWhile]]. */
  private var isDeferringCloses: Boolean = false

  /** Closes of `NavigationPrompt` requests, deferred by [[deferClosesWhile]]. */
  private val deferredCloses: mutable.Buffer[() => Unit] = mutable.Buffer()

  /** The Router calls this when a navigation comes in. It may replace a pending navigation, and
    * then ask `preventNavigation` about the new one.
    *
    * A `NavigationPrompt` that closes in `body` keeps its request until `body` ends, or until the
    * Router acts on a navigation, see [[closeDeferred]]. So if the new navigation opens a request
    * in the same prompt, its `signal` goes from the old request straight to the new one.
    *
    * Only `NavigationPrompt` defers its closes: the lower-level [[ask]] still calls `closeF`
    * before the next `openF`, in case your dialogs share something that can't be open twice.
    */
  private[waypoint] def deferClosesWhile(body: => Unit): Unit = {
    if (isDeferringCloses) {
      body
    } else {
      isDeferringCloses = true
      try {
        body
      } finally {
        isDeferringCloses = false
        closeDeferred()
      }
    }
  }

  /** Closes the requests that [[deferClosesWhile]] kept open. The Router calls this before it
    * changes the page or the URL, so that their dialogs are gone before the new page renders.
    */
  private[waypoint] def closeDeferred(): Unit = {
    val closes = deferredCloses.toList
    deferredCloses.clear()
    closes.foreach(runCloseF)
  }

  /** Reports the error if `closeF` throws, so that the answer still goes through. */
  private def runCloseF(closeF: () => Unit): Unit = {
    Try(closeF()).failed.foreach(AirstreamError.sendUnhandledError)
  }

  private def closeOrDefer(close: () => Unit): Unit = {
    if (isDeferringCloses) {
      deferredCloses += close
    } else {
      close()
    }
  }
}
