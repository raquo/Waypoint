package com.raquo.waypoint

import com.raquo.laminar.api.L._

import scala.util.Try

/** Asks the user to confirm a navigation in your own dialog. Use one instance per Router.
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

  /** The request that the dialog shows, if any. You render it. */
  val signal: StrictSignal[Option[NavigationPrompt.Request[Page, Data]]] = requestVar.signal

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
      () => requestVar.update(_.filterNot(_ eq request))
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

    private def runCloseF(closeF: () => Unit): Unit = {
      Try(closeF()).failed.foreach(AirstreamError.sendUnhandledError)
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
}
