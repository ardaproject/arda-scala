package org.ardaproject.sarati.codec

import scala.annotation.tailrec

/** Stack-safe trampoline for the binary `SaratiCodec` layer, the `Decoder` and `Encoder` value
  * layer, and the XPath evaluator.
  *
  * Derived product and sum binary codecs and the built-in binary `Option` and `List` codecs suspend
  * recursive steps with `Eval.defer`; leaf binary codecs are invoked as leaves. A custom composite
  * `SaratiCodec` that overrides only `encodeToArray` and `decode` keeps the default `encodeEval`
  * and `decodeEval` (`Eval.now` wrappers around those methods), which is host-recursive; to suspend
  * recursive child calls it must override `encodeEval` and `decodeEval` and defer them with
  * `Eval.defer`.
  *
  * The derived product and sum value-layer codecs and the composite `Option`, `List`, `Seq`,
  * `Vector`, and `Map` value-layer codecs suspend recursive steps with `Eval.defer`. Leaf value
  * codecs keep the default `Eval.now(encode(value))`/`Eval.now(decode(value))`. A custom composite
  * `Encoder` or `Decoder` that overrides only `encode`/`decode` keeps that host-recursive default
  * and must override `encodeEval`/`decodeEval` to suspend recursive calls.
  *
  * The XPath evaluator suspends recursive expression branches and internal re-entry points with
  * `Eval.defer`. Reifying the work as an [[Eval]] program and draining it with [[run]] bounds
  * recursion depth by heap instead of the JVM call stack.
  *
  * Combinators are pure; [[run]] is the single consuming operation, a `@tailrec` interpreter over
  * an immutable continuation stack.
  */
enum Eval[+A] {

  case Done[A](value: A) extends Eval[A]
  case More[A](thunk: () => Eval[A]) extends Eval[A]
  case FlatMap[A, B](fa: Eval[A], f: A => Eval[B]) extends Eval[B]

  def flatMap[B](f: A => Eval[B]): Eval[B] = FlatMap(this, f)

  def map[B](f: A => B): Eval[B] = FlatMap(this, (a: A) => Done(f(a)))

  /** Drains this program iteratively (constant call stack, heap-bounded). */
  final def run(): A = {
    @tailrec def loop(cur: Eval[Any], stack: List[Any => Eval[Any]]): A = cur match {
      case Done(a) =>
        stack match {
          case Nil => a.asInstanceOf[A] // scalafix:ok DisableSyntax.asInstanceOf
          case f :: rest => loop(f(a), rest)
        }
      case More(thunk) => loop(thunk(), stack)
      case FlatMap(fa, f) =>
        loop(fa, f.asInstanceOf[Any => Eval[Any]] :: stack) // scalafix:ok DisableSyntax.asInstanceOf
    }
    loop(this, Nil)
  }
}

object Eval {

  def now[A](a: A): Eval[A] = Done(a)

  def defer[A](a: => Eval[A]): Eval[A] = More(() => a)

  /** Sequences the programs left-to-right. The right-associated fold keeps [[run]]'s continuation
    * stack shallow for long lists.
    */
  def sequence[A](evals: List[Eval[A]]): Eval[List[A]] =
    evals.foldRight(now(List.empty[A])) { (e, acc) =>
      e.flatMap((a: A) => acc.map((as: List[A]) => a :: as))
    }
}
