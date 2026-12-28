# Chapter 10: Advanced concurrency patterns

Building on Chapter 9, this chapter covers parallel processing strategies, coordination primitives, resource-bounded concurrency, and racing patterns.

## Parallel collection processing

Processing collections in parallel while keeping safety and composability is a common need:

```scala
import org.ardaproject.eru.prelude.*
import org.ardaproject.eru.prelude.given

// Simulate different types of work with varying complexity
def lightProcessing(item: String): Eru[String, String] = {
  Eru.effect {
    s"Light: $item (${item.hashCode.abs % 100})"
  }.mapError(_.getMessage)
}

def heavyProcessing(item: String): Eru[String, String] = {
  Eru.effect {
    // Simulate CPU-intensive work
    val result = (1 to 1000).map(_ * item.hashCode).sum
    s"Heavy: $item ($result)"
  }.mapError(_.getMessage)
}

// parTraverse processes items in parallel, one fiber per element
def parallelLightWork(): Eru[String | Throwable, List[String]] = {
  val items = List("item1", "item2", "item3", "item4", "item5")
  parTraverse(items)(lightProcessing)
}

// Test parallel processing
val lightResults = parallelLightWork().attempt.unsafeRunSync()
// lightResults: Result[String | Throwable, List[String]] = Success(
//   List(
//     "Light: item1 (50)",
//     "Light: item2 (51)",
//     "Light: item3 (52)",
//     "Light: item4 (53)",
//     "Light: item5 (54)"
//   )
// )
lightResults match {
  case org.ardaproject.eru.Result.Success(results) =>
    println(s"Light processing completed: ${results.size} items")
    results.foreach(println)
  case org.ardaproject.eru.Result.Failure(error) =>
    println(s"Light processing failed: $error")
}
// Light processing completed: 5 items
// Light: item1 (50)
// Light: item2 (51)
// Light: item3 (52)
// Light: item4 (53)
// Light: item5 (54)
```

### Custom parallel processing patterns

For more control over concurrency, you can build custom parallel processing:

```scala
// Process items with custom concurrency control
def customParallelProcessing[A, B](
  items: List[A],
  maxConcurrency: Int
)(processor: A => Eru[String, B]): Eru[String | Throwable, List[B]] = {
  // Use the built-in foreachParN for bounded concurrency
  foreachParN(maxConcurrency, items)(processor)
}

// Test custom parallel processing
def testCustomParallel(): Eru[String | Throwable, List[String]] = {
  val items = (1 to 8).map(i => s"task-$i").toList

  customParallelProcessing(items, maxConcurrency = 3) { item =>
    Eru.effect {
      s"Processed $item at ${System.currentTimeMillis() % 10000}"
    }.mapError(_.getMessage)
  }
}

val customResults = testCustomParallel().unsafeRunSync()
// customResults: List[String] = List(
//   "Processed task-1 at 1243",
//   "Processed task-2 at 1243",
//   "Processed task-3 at 1243",
//   "Processed task-4 at 1244",
//   "Processed task-5 at 1244",
//   "Processed task-6 at 1244",
//   "Processed task-7 at 1244",
//   "Processed task-8 at 1244"
// )
println(s"Custom parallel processing: ${customResults.size} results")
// Custom parallel processing: 8 results
customResults.foreach(println)
// Processed task-1 at 1243
// Processed task-2 at 1243
// Processed task-3 at 1243
// Processed task-4 at 1244
// Processed task-5 at 1244
// Processed task-6 at 1244
// Processed task-7 at 1244
// Processed task-8 at 1244
```

## Coordination primitives

Advanced concurrent systems need coordination between fibers. Eru provides several primitives for fiber coordination:

### Promise-based coordination

```scala
// Promises allow one fiber to complete a value that other fibers await
def promiseCoordination(): Eru[String | Throwable, String] = {
  for {
    // Create a promise that will be completed later
    promise <- Eru.promise[String, String]

    // Fork a fiber that will complete the promise
    producer <- Eru.effect {
      // Simulate some work before completing the promise
      Thread.sleep(10) // Minimal delay for demonstration
      "Producer result"
    }.mapError(_.getMessage)
      .flatMap(result => promise.succeed(result).map(_ => ()).eru)
      .fork

    // Fork fibers that wait for the promise
    consumer1 <- promise.await
      .map(result => s"Consumer1 received: $result")
      .eru.fork

    consumer2 <- promise.await
      .map(result => s"Consumer2 received: $result")
      .eru.fork

    // Collect all results
    _ <- producer.await
    result1 <- consumer1.await
    result2 <- consumer2.await

    summary <- Eru.succeed {
      val r1 = result1 match {
        case org.ardaproject.eru.Exit.Success(value) => value
        case other => s"Consumer1 failed: $other"
      }
      val r2 = result2 match {
        case org.ardaproject.eru.Exit.Success(value) => value
        case other => s"Consumer2 failed: $other"
      }
      s"Coordination complete - $r1, $r2"
    }
  } yield summary
}

val promiseResult = promiseCoordination().attempt.unsafeRunSync()
// promiseResult: Result[String | Throwable, String] = Success(
//   "Coordination complete - Consumer1 received: Producer result, Consumer2 received: Producer result"
// )
promiseResult match {
  case org.ardaproject.eru.Result.Success(result) => println(s"Promise coordination: $result")
  case org.ardaproject.eru.Result.Failure(error) => println(s"Promise coordination failed: $error")
}
// Promise coordination: Coordination complete - Consumer1 received: Producer result, Consumer2 received: Producer result
```

### Deferred values for lazy coordination

```scala
// Deferred values provide single-assignment variables for coordination
def deferredCoordination(): Eru[Throwable, String] = {
  for {
    // Create a deferred value
    deferred <- Eru.deferred[Int]

    // Fork a computation that will complete the deferred
    computation <- Eru.effect {
      // Expensive computation
      (1 to 1000).sum
    }.mapError(_.getMessage)
      .flatMap(result => deferred.complete(result).map(_ => ()).eru)
      .fork

    // Multiple fibers can await the same deferred value
    awaiter1 <- deferred.await
      .map(value => s"Awaiter1 got: $value")
      .eru.fork

    awaiter2 <- deferred.await
      .map(value => s"Awaiter2 got: $value")
      .eru.fork

    // Collect results
    _ <- computation.await
    result1 <- awaiter1.await
    result2 <- awaiter2.await

    summary <- Eru.succeed {
      val r1 = result1 match {
        case org.ardaproject.eru.Exit.Success(value) => value
        case other => s"Failed: $other"
      }
      val r2 = result2 match {
        case org.ardaproject.eru.Exit.Success(value) => value
        case other => s"Failed: $other"
      }
      s"Deferred coordination: $r1, $r2"
    }
  } yield summary
}

val deferredResult = deferredCoordination().unsafeRunSync()
// deferredResult: String = "Deferred coordination: Awaiter1 got: 500500, Awaiter2 got: 500500"
println(deferredResult)
// Deferred coordination: Awaiter1 got: 500500, Awaiter2 got: 500500
```

## Resource-bounded concurrency

Production systems need to limit concurrent resource usage to prevent overwhelming external systems:

### Semaphore-based rate limiting

```scala
// Semaphores control access to limited resources
def semaphoreExample(): Eru[String | Throwable, List[String]] = {
  // Define a resource-intensive operation
  def limitedOperation(semaphore: Semaphore)(id: Int): Eru[String | Throwable, String] = {
    semaphore.withPermit {
      Eru.effect {
        println(s"Operation $id started (concurrent access limited)")
        // Simulate work that uses limited resources
        Thread.sleep(5) // Brief delay for demonstration
        s"Operation $id completed"
      }.mapError(_.getMessage)
    }.eru
  }

  for {
    // Create semaphore with 2 permits (max 2 concurrent operations)
    semaphore <- Eru.semaphore(2)

    // Start many operations - only 2 will run concurrently
    operations = (1 to 6).map(limitedOperation(semaphore)).toList
    fibers <- Eru.traverse(operations)(_.fork)

    // Wait for all to complete
    exits <- Eru.traverse(fibers)(_.await)
    results <- Eru.succeed(exits.collect {
      case org.ardaproject.eru.Exit.Success(value) => value
    })

  } yield results
}

val semaphoreResults = semaphoreExample().unsafeRunSync()
// Operation 2 started (concurrent access limited)
// Operation 1 started (concurrent access limited)
// Operation 3 started (concurrent access limited)
// Operation 5 started (concurrent access limited)
// Operation 4 started (concurrent access limited)
// Operation 6 started (concurrent access limited)
// semaphoreResults: List[String] = List(
//   "Operation 1 completed",
//   "Operation 2 completed",
//   "Operation 3 completed",
//   "Operation 4 completed",
//   "Operation 5 completed",
//   "Operation 6 completed"
// )
println(s"Semaphore-controlled operations: ${semaphoreResults.size} completed")
// Semaphore-controlled operations: 6 completed
semaphoreResults.foreach(println)
// Operation 1 completed
// Operation 2 completed
// Operation 3 completed
// Operation 4 completed
// Operation 5 completed
// Operation 6 completed
```

### Connection pool pattern

```scala
// Simulate a connection pool using semaphores and resource management
case class Connection(id: String) {
  def execute(query: String): String = s"$id executed: $query"
  def close(): Unit = println(s"Connection $id returned to pool")
}

class ConnectionPool(maxConnections: Int) {
  private val semaphore = Eru.semaphore(maxConnections).unsafeRunSync()
  private var connectionCounter = 0

  def withConnection[A](operation: Connection => Eru[String, A]): Eru[String | Throwable, A] = {
    semaphore.withPermit {
      for {
        // Acquire connection
        connection <- Eru.effect {
          connectionCounter += 1
          Connection(s"conn-$connectionCounter")
        }.mapError(_.getMessage)

        // Use connection with guaranteed cleanup
        result <- operation(connection).ensure(
          Eru.effect(connection.close()).mapError(_.getMessage)
        )
      } yield result
    }.eru
  }
}

def connectionPoolDemo(): Eru[String | Throwable, List[String]] = {
  val pool = ConnectionPool(maxConnections = 2)

  // Define database operations
  def databaseOperation(id: Int): Eru[String | Throwable, String] = {
    pool.withConnection { connection =>
      Eru.effect {
        connection.execute(s"SELECT * FROM table WHERE id = $id")
      }.mapError(_.getMessage)
    }
  }

  // Execute multiple database operations
  val operations = (1 to 5).map(databaseOperation).toList

  for {
    fibers <- Eru.traverse(operations)(_.fork)
    exits <- Eru.traverse(fibers)(_.await)
    results <- Eru.succeed(exits.collect {
      case org.ardaproject.eru.Exit.Success(value) => value
    })
  } yield results
}

val poolResults = connectionPoolDemo().unsafeRunSync()
// Connection conn-2 returned to pool
// Connection conn-1 returned to pool
// Connection conn-5 returned to pool
// Connection conn-4 returned to pool
// Connection conn-3 returned to pool
// poolResults: List[String] = List(
//   "conn-1 executed: SELECT * FROM table WHERE id = 1",
//   "conn-2 executed: SELECT * FROM table WHERE id = 2",
//   "conn-3 executed: SELECT * FROM table WHERE id = 3",
//   "conn-4 executed: SELECT * FROM table WHERE id = 4",
//   "conn-5 executed: SELECT * FROM table WHERE id = 5"
// )
println(s"Connection pool operations: ${poolResults.size} completed")
// Connection pool operations: 5 completed
poolResults.foreach(println)
// conn-1 executed: SELECT * FROM table WHERE id = 1
// conn-2 executed: SELECT * FROM table WHERE id = 2
// conn-3 executed: SELECT * FROM table WHERE id = 3
// conn-4 executed: SELECT * FROM table WHERE id = 4
// conn-5 executed: SELECT * FROM table WHERE id = 5
```

## Advanced racing patterns

Beyond simple racing, production systems need sophisticated timeout and racing strategies:

### Timeout with fallback

```scala
// Create timeout patterns for service calls
def serviceWithTimeout[A](
  operation: Eru[String, A],
  timeoutMs: Long,
  fallback: A
): Eru[String | Throwable, A] = {
  import java.time.Duration

  // timeoutTo runs the fallback internally when the deadline passes,
  // so the timeout never appears in the error channel
  operation.timeoutTo(Duration.ofMillis(timeoutMs), fallback)
}

// Test timeout behavior
def fastService(): Eru[String, String] = {
  Eru.effect("Fast service response").mapError(_.getMessage)
}

def slowService(): Eru[String, String] = {
  Eru.effect {
    try {
      Thread.sleep(100) // This will timeout
      "Slow service response"
    } catch {
      case _: InterruptedException =>
        Thread.currentThread().interrupt() // Restore interrupt status
        "Slow service interrupted"
    }
  }.mapError(_.getMessage)
}

def timeoutDemo(): Eru[String | Throwable, String] = {
  for {
    fastResult <- serviceWithTimeout(fastService(), 50, "Fast fallback")
    slowResult <- serviceWithTimeout(slowService(), 50, "Slow fallback")
  } yield s"Fast: $fastResult, Slow: $slowResult"
}

val timeoutResults = timeoutDemo().unsafeRunSync()
// timeoutResults: String = "Fast: Fast service response, Slow: Slow fallback"
println(s"Timeout demo: $timeoutResults")
// Timeout demo: Fast: Fast service response, Slow: Slow fallback
```

`timeoutTo` delegates to `timeout` and recovers `TimeoutException` with the fallback, so it inherits `timeout`'s cleanup behavior: the losing computation's thread receives an interrupt, its finalizers can run after the fallback is returned, and a computation that ignores interruption can keep running after return. Use `timeoutAwaitingCleanup` with the same recovery when the computation must terminate and run its finalizers before return.

### Circuit breaker pattern

```scala
import org.ardaproject.eru.prelude.given

// State for circuit breaker - immutable case class
case class CircuitBreakerState(
  failureCount: Int = 0,
  lastFailureTime: Long = 0L, // System.nanoTime(): monotonic, immune to wall-clock jumps
  isOpen: Boolean = false
)

// Functional circuit breaker using Ref for thread-safe state management.
// Note the monotonic clock: wall time (currentTimeMillis) can jump on NTP corrections and
// would shorten or lengthen the recovery window. Eru ships
// patterns.ErrorHandling.CircuitBreaker, which uses the same monotonic measurement.
class FunctionalCircuitBreaker(failureThreshold: Int, recoveryTimeoutNanos: Long) {
  private val stateRef = Eru.ref(CircuitBreakerState()).unsafeRunSync()

  def execute[A](operation: Eru[String, A]): Eru[String | Throwable, A] = {
    for {
      state <- stateRef.get
      currentTime = System.nanoTime()

      result <- if (state.isOpen && (currentTime - state.lastFailureTime) < recoveryTimeoutNanos) {
        Eru.fail("Circuit breaker is OPEN - failing fast")
      } else {
        operation.tapError { _ =>
          // Update state atomically on failure
          stateRef.update { currentState =>
            val newFailureCount = currentState.failureCount + 1
            val newState = currentState.copy(
              failureCount = newFailureCount,
              lastFailureTime = currentTime,
              isOpen = newFailureCount >= failureThreshold
            )
            if (!currentState.isOpen && newState.isOpen) {
              println(s"Circuit breaker OPENED after $newFailureCount failures")
            }
            newState
          }.map(_ => ())
        }.tap { _ =>
          // Reset state on success
          stateRef.set(CircuitBreakerState()).map(_ => ())
        }
      }
    } yield result
  }
}

def circuitBreakerDemo(): Eru[String | Throwable, List[String]] = {
  val circuitBreaker = new FunctionalCircuitBreaker(failureThreshold = 2, recoveryTimeoutNanos = 1_000_000_000L)

  // Simulate an unreliable service
  var callCount = 0
  def unreliableService(): Eru[String, String] = {
    callCount += 1
    if (callCount <= 3) {
      Eru.fail(s"Service failure #$callCount")
    } else {
      Eru.succeed(s"Service success #$callCount")
    }
  }

  // Make several calls through the circuit breaker
  val calls = (1 to 5).map { i =>
    circuitBreaker.execute(unreliableService()).attempt.map {
      case org.ardaproject.eru.Result.Success(result) => s"Call $i: SUCCESS - $result"
      case org.ardaproject.eru.Result.Failure(error) => s"Call $i: FAILURE - $error"
    }
  }.toList

  Eru.sequence(calls)
}

val circuitResults = circuitBreakerDemo().unsafeRunSync()
// Circuit breaker OPENED after 2 failures
// circuitResults: List[String] = List(
//   "Call 1: FAILURE - Service failure #1",
//   "Call 2: FAILURE - Service failure #2",
//   "Call 3: FAILURE - Service failure #3",
//   "Call 4: SUCCESS - Service success #4",
//   "Call 5: SUCCESS - Service success #5"
// )
println("Circuit breaker demo results:")
// Circuit breaker demo results:
circuitResults.foreach(println)
// Call 1: FAILURE - Service failure #1
// Call 2: FAILURE - Service failure #2
// Call 3: FAILURE - Service failure #3
// Call 4: SUCCESS - Service success #4
// Call 5: SUCCESS - Service success #5
```

## Producer-consumer patterns

Coordinate producers and consumers with backpressure handling:

```scala
// Producer-consumer pattern with bounded queues
def producerConsumerDemo(): Eru[String | Throwable, String] = {
  for {
    // Create bounded queue for backpressure
    queue <- Eru.queue[String](capacity = 3)

    // Producer fiber that adds items to queue
    producer <- Eru.traverse((1 to 5).toList) { i =>
      val item = s"item-$i"
      queue.put(item).map { _ =>
        println(s"Produced: $item")
        s"Produced $item"
      }.eru
    }.fork

    // Consumer fiber that takes items from queue
    consumer <- (for {
      item1 <- queue.take.map { item =>
        println(s"Consumer consumed: $item")
        item
      }.eru
      item2 <- queue.take.map { item =>
        println(s"Consumer consumed: $item")
        item
      }.eru
      item3 <- queue.take.map { item =>
        println(s"Consumer consumed: $item")
        item
      }.eru
    } yield List(item1, item2, item3)).fork

    // Wait for both to complete
    producerResult <- producer.await
    consumerResult <- consumer.await

    result <- (producerResult, consumerResult) match {
      case (org.ardaproject.eru.Exit.Success(produced), org.ardaproject.eru.Exit.Success(consumed)) =>
        Eru.succeed(s"Produced ${produced.size} items, consumed ${consumed.size} items")
      case (failure, _) =>
        Eru.succeed(s"Demo failed: producer=$failure")
    }

  } yield result
}

val producerConsumerResult = producerConsumerDemo().attempt.unsafeRunSync()
// Produced: item-1
// Produced: item-2
// Produced: item-3
// Consumer consumed: item-1
// Produced: item-4
// Consumer consumed: item-2
// Produced: item-5
// Consumer consumed: item-3
// producerConsumerResult: Result[String | Throwable, String] = Success(
//   "Produced 5 items, consumed 3 items"
// )
producerConsumerResult match {
  case org.ardaproject.eru.Result.Success(result) => println(s"Producer-consumer: $result")
  case org.ardaproject.eru.Result.Failure(error) => println(s"Producer-consumer failed: $error")
}
// Producer-consumer: Produced 5 items, consumed 3 items
```

## Pipeline processing patterns

Build processing pipelines with stages that can run concurrently:

```scala
// Multi-stage processing pipeline
case class Item(id: Int, data: String, processed: Boolean = false)

def pipelineDemo(): Eru[String | Throwable, List[Item]] = {

  // Stage 1: Input validation
  def validateStage(item: Item): Eru[String, Item] = {
    if (item.data.nonEmpty) {
      Eru.succeed(item.copy(data = s"validated-${item.data}"))
    } else {
      Eru.fail(s"Invalid item: ${item.id}")
    }
  }

  // Stage 2: Data transformation
  def transformStage(item: Item): Eru[String, Item] = {
    Eru.effect {
      item.copy(data = item.data.toUpperCase, processed = true)
    }.mapError(_.getMessage)
  }

  // Stage 3: Output preparation
  def outputStage(item: Item): Eru[String, Item] = {
    Eru.succeed(item.copy(data = s"${item.data}-FINAL"))
  }

  // Pipeline composition
  def processItem(item: Item): Eru[String | Throwable, Item] = {
    for {
      validated <- validateStage(item)
      transformed <- transformStage(validated)
      output <- outputStage(transformed)
    } yield output
  }

  // Process multiple items through the pipeline
  val inputItems = List(
    Item(1, "data1"),
    Item(2, "data2"),
    Item(3, ""),        // This will fail validation
    Item(4, "data4"),
    Item(5, "data5")
  )

  // Process in parallel
  for {
    fibers <- Eru.traverse(inputItems)(item => processItem(item).attempt.fork)
    exits <- Eru.traverse(fibers)(_.await)
    results <- Eru.succeed {
      exits.collect {
        case org.ardaproject.eru.Exit.Success(org.ardaproject.eru.Result.Success(item)) => item
      }
    }
  } yield results
}

val pipelineResults = pipelineDemo().unsafeRunSync()
// pipelineResults: List[Item] = List(
//   Item(id = 1, data = "VALIDATED-DATA1-FINAL", processed = true),
//   Item(id = 2, data = "VALIDATED-DATA2-FINAL", processed = true),
//   Item(id = 4, data = "VALIDATED-DATA4-FINAL", processed = true),
//   Item(id = 5, data = "VALIDATED-DATA5-FINAL", processed = true)
// )
println(s"Pipeline processing completed ${pipelineResults.size} items:")
// Pipeline processing completed 4 items:
pipelineResults.foreach { item =>
  println(s"  Item ${item.id}: ${item.data} (processed: ${item.processed})")
}
//   Item 1: VALIDATED-DATA1-FINAL (processed: true)
//   Item 2: VALIDATED-DATA2-FINAL (processed: true)
//   Item 4: VALIDATED-DATA4-FINAL (processed: true)
//   Item 5: VALIDATED-DATA5-FINAL (processed: true)
```

## Error isolation and recovery

Advanced error handling patterns for concurrent systems:

```scala
// Bulkhead pattern - isolate failures between different service groups
def bulkheadPattern(): Eru[String | Throwable, String] = {

  // Critical service group
  def criticalService(): Eru[String, String] = {
    Eru.succeed("Critical service OK")
  }

  // Non-critical service group
  def nonCriticalService(): Eru[String, String] = {
    Eru.fail("Non-critical service failed")
  }

  // Optional service group
  def optionalService(): Eru[String, String] = {
    Eru.succeed("Optional service OK")
  }

  for {
    // Run service groups in parallel with isolated error handling
    criticalFiber <- criticalService().fork
    nonCriticalFiber <- nonCriticalService().attempt.fork  // Isolate failures
    optionalFiber <- optionalService().attempt.fork        // Isolate failures

    // Collect results with different error handling strategies
    critical <- criticalFiber.await.flatMap {
      case org.ardaproject.eru.Exit.Success(result) => Eru.succeed(result)
      case org.ardaproject.eru.Exit.Failure(error) => Eru.fail(s"Critical failure: $error")
      case other => Eru.fail(s"Critical system error: $other")
    }

    nonCritical <- nonCriticalFiber.await.map {
      case org.ardaproject.eru.Exit.Success(org.ardaproject.eru.Result.Success(result)) => result
      case _ => "Non-critical fallback"  // Failures are acceptable
    }

    optional <- optionalFiber.await.map {
      case org.ardaproject.eru.Exit.Success(org.ardaproject.eru.Result.Success(result)) => result
      case _ => "Optional disabled"      // Failures are ignored
    }

    summary <- Eru.succeed(s"Services: critical=[$critical], non-critical=[$nonCritical], optional=[$optional]")

  } yield summary
}

val bulkheadResult = bulkheadPattern().attempt.unsafeRunSync()
// bulkheadResult: Result[String | Throwable, String] = Success(
//   "Services: critical=[Critical service OK], non-critical=[Non-critical fallback], optional=[Optional service OK]"
// )
bulkheadResult match {
  case org.ardaproject.eru.Result.Success(result) => println(s"Bulkhead pattern: $result")
  case org.ardaproject.eru.Result.Failure(error) => println(s"Bulkhead pattern failed: $error")
}
// Bulkhead pattern: Services: critical=[Critical service OK], non-critical=[Non-critical fallback], optional=[Optional service OK]
```

## Per-key state and throttling

When managing many independent resources (domains in a crawler, tenants in a SaaS system, connections per host), global primitives like `Ref[Map[K, V]]` or a single `Semaphore` require one lock or CAS for every operation. Eru provides two per-key primitives that remove that contention.

### RefMap: per-key atomic state

A `Ref[Map[K, V]]` requires a global CAS on every update, so updates to unrelated keys contend with each other. `RefMap` uses a `ConcurrentHashMap` internally, so updates to different keys do not share a lock:

```scala
import org.ardaproject.eru.prelude.*
import org.ardaproject.eru.prelude.given

// Track per-domain crawl state
case class DomainState(pagesVisited: Int, lastStatus: Int)

val crawlerState: RefMap[String, DomainState] = RefMap.make[String, DomainState].unsafeRunSync()
// crawlerState: RefMap[String, DomainState] = org.ardaproject.eru.RefMap$RuntimeRefMap@460d722

// Initialize state for two domains
crawlerState.put("example.com", DomainState(0, 200)).unsafeRunSync()
// res16: Option[DomainState] = None
crawlerState.put("other.org", DomainState(0, 200)).unsafeRunSync()
// res17: Option[DomainState] = None

// Atomic per-key update — updating "example.com" never contends with "other.org"
crawlerState.update("example.com")(s => s.copy(pagesVisited = s.pagesVisited + 1)).unsafeRunSync()
// res18: Option[DomainState] = Some(
//   DomainState(pagesVisited = 1, lastStatus = 200)
// )

// updateOrCreate handles the "first visit" case without a separate check
crawlerState.updateOrCreate("new-site.io", DomainState(1, 200)) { s =>
  s.copy(pagesVisited = s.pagesVisited + 1)
}.unsafeRunSync()
// res19: DomainState = DomainState(pagesVisited = 1, lastStatus = 200)

// Read current state
val state = crawlerState.toMap.unsafeRunSync()
// state: Map[String, DomainState] = Map(
//   "other.org" -> DomainState(pagesVisited = 0, lastStatus = 200),
//   "example.com" -> DomainState(pagesVisited = 1, lastStatus = 200),
//   "new-site.io" -> DomainState(pagesVisited = 1, lastStatus = 200)
// )
println(s"Tracking ${state.size} domains")
// Tracking 3 domains
state.foreach { case (domain, s) =>
  println(s"  $domain: ${s.pagesVisited} pages visited")
}
//   other.org: 0 pages visited
//   example.com: 1 pages visited
//   new-site.io: 1 pages visited
```

Use `RefMap` instead of `Ref[Map[K, V]]` when you have many keys with independent update patterns.

### KeyedSemaphore: per-key concurrency limits

A global `Semaphore(10)` limits total concurrency to 10, regardless of which resource is being accessed. `KeyedSemaphore` creates independent semaphores per key, so you can enforce per-host limits without hosts starving each other:

```scala
// Per-host concurrency limiter: max 2 concurrent requests per host
val limiter: KeyedSemaphore[String] = KeyedSemaphore.make[String](2).unsafeRunSync()
// limiter: KeyedSemaphore[String] = org.ardaproject.eru.KeyedSemaphore$RuntimeKeyedSemaphore@fc01367

def fetchPage(host: String, path: String): Eru[String | Throwable, String] = {
  limiter.withPermit(host) {
    Eru.effect {
      // At most 2 fibers run here per host, but different hosts run independently
      s"Fetched $host$path"
    }.mapError(_.getMessage)
  }.eru // Suspending -> Eru: withPermit may block, so it suspends
}

// These two share the "example.com" semaphore (max 2 concurrent)
val f1 = fetchPage("example.com", "/page1").fork.unsafeRunSync()
// f1: Fiber[String | Throwable, String] = UnifiedFiber(3165453282182712137, active)
val f2 = fetchPage("example.com", "/page2").fork.unsafeRunSync()
// f2: Fiber[String | Throwable, String] = UnifiedFiber(3165453282182712138, active)

// This uses a separate "other.org" semaphore — never blocked by example.com
val f3 = fetchPage("other.org", "/index").fork.unsafeRunSync()
// f3: Fiber[String | Throwable, String] = UnifiedFiber(3165453282182712139, active)

val r1 = f1.await.unsafeRunSync()
// r1: Exit[String | Throwable, String] = Success("Fetched example.com/page1")
val r2 = f2.await.unsafeRunSync()
// r2: Exit[String | Throwable, String] = Success("Fetched example.com/page2")
val r3 = f3.await.unsafeRunSync()
// r3: Exit[String | Throwable, String] = Success("Fetched other.org/index")
println(s"Results: $r1, $r2, $r3")
// Results: Success(Fetched example.com/page1), Success(Fetched example.com/page2), Success(Fetched other.org/index)

// Inspect active keys
val activeHosts = limiter.activeKeys.unsafeRunSync()
// activeHosts: Set[String] = Set("other.org", "example.com")
println(s"Active hosts: $activeHosts")
// Active hosts: Set(other.org, example.com)
```

Use `KeyedSemaphore` instead of a global `Semaphore` when different keys should have independent concurrency limits.

## Key takeaways

The building blocks of concurrent systems:

Parallel processing: `parTraverse` forks one fiber per element; `foreachParN` bounds concurrency.

Coordination primitives: `Promise`, `Deferred`, and `Semaphore` coordinate independent fibers.

Resource bounding: semaphores and connection pools bound resource use and provide backpressure.

Racing: timeout patterns, circuit breakers, and fallback strategies handle failures and slow dependencies.

Pipeline processing: multi-stage pipelines compose from forked stages.

Error isolation: bulkhead patterns stop failures in one component from cascading to others.

Per-key primitives: `RefMap` and `KeyedSemaphore` keep updates to different keys lock-free relative to each other, so per-domain state tracking and per-host concurrency limits need no global bottleneck.

These patterns bound concurrency and isolate failures.

## What's next

Chapter 11 covers Eru's observability system: `EruObserver`, structured events, performance monitoring, and debugging techniques for concurrent programs.