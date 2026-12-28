# Chapter 9: Introduction to fibers

This chapter introduces fibers: how to fork work, await results, and interrupt computations. If you've used threads before, the fork/await model will feel familiar, with explicit interruption and typed outcomes on top. This chapter focuses on patterns that work on the JVM runtime.

## What are fibers?

A fiber is an Eru program running concurrently on its own virtual thread. Forked fibers are contained by structured scopes: a fiber forked inside a scope dies with that scope (interrupted with the real parent identity and exit, then awaited). At the root, fibers are tracked by the runtime and released only by an explicit `cleanup()` or `shutdownRootFibers` — there is no automatic handling at program exit.

On the JVM, fibers run on Java virtual threads (a JDK 21 feature; Eru targets JDK 25).

```scala
import org.ardaproject.eru.prelude.*
import org.ardaproject.eru.prelude.given

// A simple program that represents background work
def longRunningTask(id: Int): Eru[String, String] = {
  Eru.effect {
    // Simulate some computation
    val result = (1 to 1000).sum + id
    s"Task $id completed with result $result"
  }.mapError(_.getMessage)
}

// Fork a program into a fiber - it starts running immediately
val fiberProgram = for {
  fiber  <- longRunningTask(1).fork
  _      <- Eru.effect(println("Task forked, continuing..."))
  result <- fiber.await
} yield result
// fiberProgram: Eru[Throwable, Exit[String, String]] = Chain(
//   source = MapChain(
//     source = Attempt(
//       EffectTotal(
//         org.ardaproject.eru.RuntimeBackend$$$Lambda/0x000000000e9b90d8@e319d21
//       )
//     ),
//     f = org.ardaproject.eru.RuntimeBackend$$$Lambda/0x000000000e9b95c8@4929031b
//   ),
//   cont = Step(
//     f = repl.MdocSession$MdocApp$$Lambda/0x000000000e9b23d0@68a6e559,
//     next = End()
//   )
// )

// Run the program
val fiberResult = fiberProgram.attempt.unsafeRunSync()
// Task forked, continuing...
// fiberResult: Result[Throwable, Exit[String, String]] = Success(
//   Success("Task 1 completed with result 500501")
// )
fiberResult match {
  case org.ardaproject.eru.Result.Success(outcome) =>
    outcome match {
      case org.ardaproject.eru.Exit.Success(value) => println(s"Fiber succeeded: $value")
      case org.ardaproject.eru.Exit.Failure(error) => println(s"Fiber failed: $error")
      case org.ardaproject.eru.Exit.Die(throwable) => println(s"Fiber died: $throwable")
      case org.ardaproject.eru.Exit.Interrupt(fiberId, cause) => println("Fiber was interrupted")
    }
  case org.ardaproject.eru.Result.Failure(error) => println(s"Runtime error: $error")
}
// Fiber succeeded: Task 1 completed with result 500501
```

Notice how `fork` returns immediately while the task runs in the background, and `await` collects the result. The `fork` operation returns an `Eru[Nothing, Fiber[E, A]]`: starting a fiber is non-blocking and infallible, and you get back a reference to the fiber, not the result of its computation.

## Fiber lifecycle

Understanding the fiber lifecycle helps you use them effectively:

```scala
def demonstrateLifecycle(): Eru[String, String] = {
  for {
    // 1. Creation - fiber is created and starts running
    fiber <- Eru.effect(println("Starting background work...")).fork
    
    // 2. The main fiber continues while the background fiber runs
    _ <- Eru.effect(println("Main fiber continues...")).mapError(_.getMessage)
    
    // 3. Awaiting - wait for the background fiber to complete
    result <- fiber.await
    
    // 4. The result is an Exit that tells us how the fiber completed
    finalMessage <- result match {
      case org.ardaproject.eru.Exit.Success(value) => 
        Eru.succeed("Background work completed successfully")
      case org.ardaproject.eru.Exit.Failure(error) => 
        Eru.succeed(s"Background work failed: $error")
      case org.ardaproject.eru.Exit.Die(throwable) => 
        Eru.succeed(s"Background work died: $throwable")
      case org.ardaproject.eru.Exit.Interrupt(fiberId, cause) => 
        Eru.succeed("Background work was interrupted")
    }
  } yield finalMessage
}

val lifecycleResult = demonstrateLifecycle().unsafeRunSync()
// Starting background work...
// Main fiber continues...
// lifecycleResult: String = "Background work completed successfully"
println(lifecycleResult)
// Background work completed successfully
```

## Basic fiber operations

### Forking independent work

```scala
def processItem(item: String): Eru[String, String] = {
  Eru.effect {
    // Simulate processing by computing something
    val hash = item.hashCode.abs % 1000
    s"Processed: $item (hash: $hash)"
  }.mapError(_.getMessage)
}

// Process multiple items concurrently
def processConcurrently(): Eru[String, List[String]] = {
  val items = List("item1", "item2", "item3")
  
  for {
    // Fork all tasks
    fibers <- Eru.collectAll(items.map(item => processItem(item).fork))
    
    // Await all results
    exits <- Eru.collectAll(fibers.map(_.await))
    
    // Extract successful results
    results <- Eru.succeed(exits.collect {
      case org.ardaproject.eru.Exit.Success(value) => value
    })
  } yield results
}

val concurrentResults = processConcurrently().unsafeRunSync()
// concurrentResults: List[String] = List(
//   "Processed: item1 (hash: 950)",
//   "Processed: item2 (hash: 951)",
//   "Processed: item3 (hash: 952)"
// )
println(s"Processed ${concurrentResults.size} items: ${concurrentResults.mkString(", ")}")
// Processed 3 items: Processed: item1 (hash: 950), Processed: item2 (hash: 951), Processed: item3 (hash: 952)
```

### Racing operations

Sometimes you want to run multiple operations and take the first one that completes:

```scala
def fastService(): Eru[String, String] = {
  Eru.effect {
    // Fast computation
    "Fast service response"
  }.mapError(_.getMessage)
}

def slowService(): Eru[String, String] = {
  Eru.effect {
    // Slower computation
    val result = (1 to 10000).map(_ * 2).sum
    s"Slow service response: $result"
  }.mapError(_.getMessage)
}

// Race two services and take the first response
def raceServices(): Eru[String | Throwable, String] = {
  fastService().race(slowService()).map {
    case Left(fastResult) => s"Fast won: $fastResult"
    case Right(slowResult) => s"Slow won: $slowResult"
  }
}

val raceResult = raceServices().attempt.unsafeRunSync()
// raceResult: Result[String | Throwable, String] = Success(
//   "Fast won: Fast service response"
// )
println(s"Race result: $raceResult")
// Race result: Success(Fast won: Fast service response)
```

## Fiber cleanup

Forked fibers are contained by structured scopes, and root fibers are tracked by the runtime.

### Fiber tracking and cleanup

```
Parent Fiber (main program)
├── Child Fiber 1 (forked task)
├── Child Fiber 2 (forked task)
└── Child Fiber 3 (forked task)

When the parent's scope unwinds:
→ Children still running are interrupted with ParentTerminated
→ Joined children are awaited; daemons unwind asynchronously
→ No child outlives its parent's scope
```

At the root (no parent scope), tracked fibers are released only when you call `runtime.cleanup()` or `shutdownRootFibers` — both interrupt the remaining root fibers and await them. There is no shutdown hook; an application that wants an orderly end calls cleanup itself.

This hierarchical structure ensures that:

```scala
def parentFiberDemo(): Eru[String, String] = {
  for {
    // Start a background task
    backgroundFiber <- Eru.effect {
      // Background computation
      (1 to 5000).sum.toString
    }.mapError(_.getMessage).fork
    
    // Do some quick work
    quickResult <- Eru.effect("Quick work done").mapError(_.getMessage)
    
    // We do not await the background fiber here. At the root it keeps running
    // until it completes or the runtime's cleanup() interrupts it.
    
  } yield quickResult
}

val parentResult = parentFiberDemo().unsafeRunSync()
// parentResult: String = "Quick work done"
println(s"Parent result: $parentResult")
// Parent result: Quick work done
```

## Error handling with fibers

Fibers isolate errors: a failing fiber does not crash other fibers.

```scala
def reliableTask(): Eru[String, String] = {
  Eru.effect("Reliable task completed").mapError(_.getMessage)
}

def unreliableTask(): Eru[String, String] = {
  Eru.fail("Unreliable task failed")
}

def handleFiberErrors(): Eru[String, String] = {
  for {
    // Fork both tasks
    reliableFiber <- reliableTask().fork
    unreliableFiber <- unreliableTask().fork
    
    // Await both
    reliableExit <- reliableFiber.await
    unreliableExit <- unreliableFiber.await
    
    // Handle the results
    summary <- Eru.succeed {
      val reliable = reliableExit match {
        case org.ardaproject.eru.Exit.Success(value) => s"Reliable: $value"
        case org.ardaproject.eru.Exit.Failure(error) => s"Reliable failed: $error"
        case org.ardaproject.eru.Exit.Die(throwable) => s"Reliable died: $throwable"
        case org.ardaproject.eru.Exit.Interrupt(fiberId, cause) => "Reliable interrupted"
      }
      
      val unreliable = unreliableExit match {
        case org.ardaproject.eru.Exit.Success(value) => s"Unreliable: $value"
        case org.ardaproject.eru.Exit.Failure(error) => s"Unreliable failed: $error"
        case org.ardaproject.eru.Exit.Die(throwable) => s"Unreliable died: $throwable"
        case org.ardaproject.eru.Exit.Interrupt(fiberId, cause) => "Unreliable interrupted"
      }
      
      s"$reliable | $unreliable"
    }
  } yield summary
}

val errorHandlingResult = handleFiberErrors().unsafeRunSync()
// errorHandlingResult: String = "Reliable: Reliable task completed | Unreliable failed: Unreliable task failed"
println(errorHandlingResult)
// Reliable: Reliable task completed | Unreliable failed: Unreliable task failed
```

## Cooperative interruption

Fibers support cooperative interruption, allowing graceful cancellation:

```scala
def interruptibleTask(): Eru[Nothing, String] = {
  // interruptibleBlocking maps InterruptedException to Exit.Interrupt
  Eru.interruptibleBlocking {
    Thread.sleep(5_000)
    "Task completed"
  }
}

def demonstrateInterruption(): Eru[String, String] = {
  for {
    // Start a task
    longTask <- interruptibleTask().fork
    
    // Immediately interrupt for demonstration
    _ <- Eru.effect {
      println("Interrupting task...")
    }.mapError(_.getMessage)
    
    _ <- longTask.interrupt(InterruptCause.Cancelled(Some("User requested cancellation")))
    
    // Check the result
    result <- longTask.await
    
    message <- result match {
      case org.ardaproject.eru.Exit.Success(value) =>
        Eru.succeed(s"Task completed: $value")
      case org.ardaproject.eru.Exit.Interrupt(fiberId, cause) =>
        Eru.succeed(s"Task was interrupted: $cause")
      case other =>
        Eru.succeed(s"Other outcome: $other")
    }
  } yield message
}

val interruptionResult = demonstrateInterruption().unsafeRunSync()
// Interrupting task...
// interruptionResult: String = "Task was interrupted: Cancelled(Some(User requested cancellation))"
println(interruptionResult)
// Task was interrupted: Cancelled(Some(User requested cancellation))
```

Interruption is cooperative through Java thread interruption: the runtime signals the fiber's thread with an interrupt, and the thunk decides how to respond. An `InterruptedException` raised while evaluating the thunk is interruption; in a fiber context the fiber completes with `Exit.Interrupt`. A thunk that ignores the interrupt and returns normally succeeds with its value. Finalizers registered with `ensure` or `bracket` run when the fiber terminates; a losing participant in `race` or `timeout` can terminate after those operations return.

## Parallel collection processing

A common pattern is processing collections in parallel:

```scala
def processNumber(n: Int): Eru[String, Int] = {
  Eru.effect {
    // Simple computation
    n * 2
  }.mapError(_.getMessage)
}

// Process a list of numbers in parallel
def parallelProcessing(): Eru[String | Throwable, List[Int]] = {
  val numbers = (1 to 10).toList
  
  // Use parTraverse for parallel processing
  parTraverse(numbers)(processNumber)
}

val parallelResult = parallelProcessing().attempt.unsafeRunSync()
// parallelResult: Result[String | Throwable, List[Int]] = Success(
//   List(2, 4, 6, 8, 10, 12, 14, 16, 18, 20)
// )
parallelResult match {
  case org.ardaproject.eru.Result.Success(results) => 
    println(s"Processed ${results.size} numbers: ${results.mkString(", ")}")
  case org.ardaproject.eru.Result.Failure(error) => 
    println(s"Processing failed: $error")
}
// Processed 10 numbers: 2, 4, 6, 8, 10, 12, 14, 16, 18, 20
```

## Resource safety with fibers

Fibers compose with resource management:

```scala
case class DatabaseConnection(id: String) {
  def query(sql: String): String = s"$id: Query result for $sql"
  def close(): Unit = println(s"Closed connection $id")
}

def openConnection(id: String): Eru[String, DatabaseConnection] = {
  Eru.effect(DatabaseConnection(id)).mapError(_.getMessage)
}

def queryInBackground(connectionId: String): Eru[String, String] = {
  openConnection(connectionId).flatMap { connection =>
    // Query in a background fiber with guaranteed cleanup
    Eru.effect(connection.query("SELECT * FROM users"))
      .mapError(_.getMessage)
      .fork
      .flatMap(_.await)
      .map {
        case org.ardaproject.eru.Exit.Success(result) => result
        case org.ardaproject.eru.Exit.Failure(error) => s"Query failed: $error"
        case org.ardaproject.eru.Exit.Die(throwable) => s"Query died: $throwable"
        case org.ardaproject.eru.Exit.Interrupt(fiberId, cause) => "Query interrupted"
      }
      .ensure(Eru.effect(connection.close()).mapError(_.getMessage))
  }
}

val resourceResult = queryInBackground("conn-1").unsafeRunSync()
// Closed connection conn-1
// resourceResult: String = "conn-1: Query result for SELECT * FROM users"
println(resourceResult)
// conn-1: Query result for SELECT * FROM users
```

## Fiber patterns

### Fire-and-forget pattern

```scala
def backgroundLogging(message: String): Eru[String, Unit] = {
  Eru.effect {
    // Immediate logging for demonstration
    println(s"LOG: $message")
  }.mapError(_.getMessage)
}

def fireAndForget(): Eru[String, String] = {
  for {
    // Start background logging but don't wait for it
    _ <- backgroundLogging("User action performed").forkDaemon
    
    // Continue with main work
    result <- Eru.succeed("Main work completed")
  } yield result
  // forkDaemon: not joined, not tracked at the root. Inside a structured scope the
  // daemon is still interrupted when the scope unwinds; at the root it lives until
  // the JVM exits.
}

val fireForgetResult = fireAndForget().unsafeRunSync()
// fireForgetResult: String = "Main work completed"
println(fireForgetResult)
// Main work completed
// LOG: User action performed
```

### Timeout pattern

```scala
// Timeout with Eru's real timer: the effect races against a logical deadline on the
// backend's timer wheel, and a loss surfaces as java.util.concurrent.TimeoutException.
def timeoutOperation[E, A](
  operation: Eru[E, A]
): Eru[E | java.util.concurrent.TimeoutException | Throwable, A] =
  operation.timeout(java.time.Duration.ofSeconds(2))

def slowOperation(): Eru[String, String] = {
  Eru.effect {
    "Slow operation completed"
  }.mapError(_.getMessage)
}

// A quick operation completes before the deadline; the timeout never fires.
val timeoutResult = timeoutOperation(slowOperation()).attempt.unsafeRunSync()
// timeoutResult: Result[String | Throwable, String] = Success(
//   "Slow operation completed"
// )
println(s"Timeout result: $timeoutResult")
// Timeout result: Success(Slow operation completed)
```

`timeout` is implemented as a race between the effect and a sleep participant. When the timer wins, the effect's thread receives an interrupt and the timeout fails with `TimeoutException` without awaiting the effect's finalizers, so the losing computation's finalizers can run after return. The duration is a cancellation request, not a hard deadline on the computation: a computation that ignores interruption can keep running after return. `timeoutAwaitingCleanup` waits for the computation to terminate and its finalizers to run before failing with `TimeoutException`, so when the computation ignores interruption its return is not bounded by the timeout duration.

## Key takeaways

This chapter introduced:

Lightweight concurrency: fibers run on Java virtual threads, which cost less to create than platform threads.

Tracked fibers: scopes contain their children (interrupted and awaited at unwind); root fibers are released by an explicit `cleanup()`/`shutdownRootFibers`, never automatically at exit.

Safe error isolation: a failing fiber does not crash other fibers.

Composable operations: fork, await, race, and interrupt compose with other Eru patterns.

Resource safety: fibers compose with resource management and cleanup patterns.

Cooperative interruption: a fiber's finalizers run before it terminates. `race` and `timeout` can return before a losing computation terminates; `raceAwaitingLoser` and `timeoutAwaitingCleanup` wait for it.

## What's next

Chapter 10 covers advanced concurrency patterns: parallel processing, coordination primitives, and resource-bounded concurrency.