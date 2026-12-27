package org.ardaproject.eru.internal

import org.ardaproject.eru.{Eru, Exit}

final class InterpreterResult[+E, +A](
  val exit: Exit[E, A],
  val finalizers: List[() => Eru[Nothing, Unit]]
)
