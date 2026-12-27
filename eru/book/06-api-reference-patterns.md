# Chapter 6: API reference and patterns

This chapter is a reference to Eru's API patterns. Rather than listing every method, it covers the patterns that recur in Eru programs.

## Core construction patterns

### Creating Programs

```scala
import org.ardaproject.eru.prelude.*

// Pure success - no effects
val success = Eru.succeed(42)
// success: Eru[Nothing, Int] = Succeed(42)

// Pure failure - no effects  
val failure = Eru.fail("Something went wrong")
// failure: Eru[String, Nothing] = Fail("Something went wrong")

// Suspend side effects safely
val effect = Eru.effect {
  println("This runs when executed")
  scala.util.Random.nextInt(100)
}
// effect: Eru[Throwable, Int] = Effect(
//   org.ardaproject.eru.Eru$$$Lambda/0x000000000e86b888@684c1e94
// )

// From Option
val fromOption = Eru.fromOption(Some(42), "Value missing")
// fromOption: Eru[String, Int] = Suspend(
//   org.ardaproject.eru.Eru$$$Lambda/0x000000000e9a9880@590bdaf5
// )

// From Try
import scala.util.Try
val fromTry = Eru.fromTry(Try(10 / 2))
// fromTry: Eru[Throwable, Int] = Effect(
//   org.ardaproject.eru.Eru$$$Lambda/0x000000000e86b888@bec4f9f
// )

// From Either
val fromEither = Eru.fromEither(Right(42): Either[String, Int])
// fromEither: Eru[String, Int] = Succeed(42)
```

### Conditional construction

```scala
// Conditional success/failure
def validateAge(age: Int): Eru[String, Int] = 
  if (age >= 18) Eru.succeed(age) else Eru.fail("Must be 18 or older")

// Conditional effects
def processFile(path: String): Eru[String, String] = 
  if (java.nio.file.Files.exists(java.nio.file.Paths.get(path))) {
    Eru.effect(scala.io.Source.fromFile(path).mkString).mapError(_.getMessage)
  } else {
    Eru.fail("File not found")
  }
```

## Error handling patterns

### The Ergonomic `.fold()` Pattern

Use `.attempt.map(_.fold())` for explicit error handling:

```scala
val riskyOperation: Eru[String, Int] = Eru.fail("Database error")
// riskyOperation: Eru[String, Int] = Fail("Database error")

// Better - the direct way
val handled = riskyOperation.attempt.map(_.fold(
  ifFailure = error => s"Error: $error",
  ifSuccess = value => s"Success: $value"
))
// handled: Eru[Nothing, String] = MapChain(
//   source = Attempt(Fail("Database error")),
//   f = repl.MdocSession$MdocApp$$Lambda/0x000000000ea3ce30@360fd6d5
// )

val result = handled.unsafeRunSync()
// result: String = "Error: Database error"
println(result)
// Error: Database error
```

### Recovery patterns

```scala
val unreliableService: Eru[String, String] = Eru.fail("Service down")
// unreliableService: Eru[String, String] = Fail("Service down")

// Pattern 1: Simple fallback with specific error matching
val withFallback = unreliableService.fallback {
  case "Service down" => "Using cached data"
  case "Timeout" => "Using backup service"
}
// withFallback: Eru[String, String] = RecoverWith(
//   source = Fail("Service down"),
//   pf = <function1>
// )

// Pattern 2: Recover to pure values
val recovered = unreliableService.recover {
  case "Service down" => "Default value"
}
// recovered: Eru[String, String] = RecoverWith(
//   source = Fail("Service down"),
//   pf = <function1>
// )

// Pattern 3: Recover with new Eru programs
val recoveredWith = unreliableService.recoverWith {
  case "Service down" => Eru.succeed("Backup data")
  case "Timeout" => Eru.effect { loadFromCache() }
}
// recoveredWith: Eru[String | Throwable, String] = RecoverWith(
//   source = Fail("Service down"),
//   pf = <function1>
// )

def loadFromCache(): String = "Cached value"

val fallbackResult = withFallback.unsafeRunSync()
// fallbackResult: String = "Using cached data"
println(fallbackResult)
// Using cached data
```

### Alternative Strategies with `orElse`

```scala
val primary: Eru[String, String] = Eru.fail("Primary failed")
// primary: Eru[String, String] = Fail("Primary failed")
val secondary: Eru[String, String] = Eru.succeed("Secondary works")
// secondary: Eru[String, String] = Succeed("Secondary works")

// Try alternatives in sequence
val firstSuccess = primary.orElse(secondary)
// firstSuccess: Eru[String, String] = RecoverWith(
//   source = Fail("Primary failed"),
//   pf = <function1>
// )

val orElseResult = firstSuccess.unsafeRunSync()
// orElseResult: String = "Secondary works"
println(orElseResult)
// Secondary works
```

### Error type transformation

```scala
enum NetworkError:
  case Timeout, ConnectionFailed, InvalidResponse

enum BusinessError:
  case ServiceUnavailable, InvalidData, ProcessingFailed

val networkCall: Eru[NetworkError, String] = Eru.fail(NetworkError.Timeout)
// networkCall: Eru[NetworkError, String] = Fail(Timeout)

// Transform error types
val businessCall = networkCall.mapError {
  case NetworkError.Timeout => BusinessError.ServiceUnavailable
  case NetworkError.ConnectionFailed => BusinessError.ServiceUnavailable
  case NetworkError.InvalidResponse => BusinessError.InvalidData
}
// businessCall: Eru[BusinessError, String] = MapError(
//   source = Fail(Timeout),
//   f = repl.MdocSession$MdocApp$$Lambda/0x000000000ea40b68@78e83ffe
// )

val transformedResult = businessCall.attempt.unsafeRunSync()
// transformedResult: Result[BusinessError, String] = Failure(
//   ServiceUnavailable
// )
println(transformedResult)
// Failure(ServiceUnavailable)
```

## Composition patterns

### Sequential Composition with For-Comprehensions

```scala
def fetchUser(id: Int): Eru[String, String] = 
  if (id > 0) Eru.succeed(s"User-$id") else Eru.fail("Invalid ID")

def fetchProfile(user: String): Eru[String, String] = 
  Eru.succeed(s"Profile for $user")

def sendEmail(profile: String): Eru[String, String] = 
  Eru.succeed(s"Email sent to $profile")

// Sequential operations with dependency
val pipeline = for {
  user    <- fetchUser(123)
  profile <- fetchProfile(user)
  result  <- sendEmail(profile)
} yield result
// pipeline: Eru[String, String] = Succeed(
//   "Email sent to Profile for User-123"
// )

val pipelineResult = pipeline.unsafeRunSync()
// pipelineResult: String = "Email sent to Profile for User-123"
println(pipelineResult)
// Email sent to Profile for User-123
```

### Parallel Composition with `zip`

```scala
val config = Eru.succeed("production")
// config: Eru[Nothing, String] = Succeed("production")
val version = Eru.succeed("1.0.0")
// version: Eru[Nothing, String] = Succeed("1.0.0")
val features = Eru.succeed(List("auth", "api"))
// features: Eru[Nothing, List[String]] = Succeed(List("auth", "api"))

// Combine independent computations
val appInfo = config.zip(version).zip(features).map {
  case ((env, ver), feats) => s"App $ver in $env with ${feats.mkString(",")}"
}
// appInfo: Eru[Nothing, String] = MapChain(
//   source = Zip(
//     left = Zip(left = Succeed("production"), right = Succeed("1.0.0")),
//     right = Succeed(List("auth", "api"))
//   ),
//   f = repl.MdocSession$MdocApp$$Lambda/0x000000000ea42a58@797d4066
// )

val appResult = appInfo.unsafeRunSync()
// appResult: String = "App 1.0.0 in production with auth,api"
println(appResult)
// App 1.0.0 in production with auth,api

// Zip with custom combination
val customZip = config.zip(version).map { (env, ver) =>
  s"Environment: $env, Version: $ver"
}
// customZip: Eru[Nothing, String] = MapChain(
//   source = Zip(left = Succeed("production"), right = Succeed("1.0.0")),
//   f = repl.MdocSession$MdocApp$$Lambda/0x000000000ea434a8@63315dfb
// )

val customResult = customZip.unsafeRunSync()
// customResult: String = "Environment: production, Version: 1.0.0"
println(customResult)
// Environment: production, Version: 1.0.0
```

### Transformation patterns

```scala
val numbers = Eru.succeed(List(1, 2, 3, 4, 5))
// numbers: Eru[Nothing, List[Int]] = Succeed(List(1, 2, 3, 4, 5))

// Transform success values
val doubled = numbers.map(_.map(_ * 2))
// doubled: Eru[Nothing, List[Int]] = Succeed(List(2, 4, 6, 8, 10))
val filtered = doubled.map(_.filter(_ > 5))
// filtered: Eru[Nothing, List[Int]] = Succeed(List(6, 8, 10))
val summed = filtered.map(_.sum)
// summed: Eru[Nothing, Int] = Succeed(24)

val transformResult = summed.unsafeRunSync()
// transformResult: Int = 24
println(transformResult)
// 24

// Chain transformations
val chained = Eru.succeed(42)
  .map(_ + 8)
  .map(_.toString)
  .map(s => s"Result: $s")
// chained: Eru[Nothing, String] = Succeed("Result: 50")

val chainedResult = chained.unsafeRunSync()
// chainedResult: String = "Result: 50"
println(chainedResult)
// Result: 50
```

## Resource management patterns

### Manual Resource Management Pattern

```scala
case class Resource(name: String) {
  def use(): String = s"Using $name"
  def close(): Unit = println(s"Closing $name")
}

def openResource(): Eru[String, Resource] = 
  Eru.succeed(Resource("Database"))

def useResource(resource: Resource): Eru[String, String] = 
  Eru.succeed(resource.use())

// Manual resource management with try/finally pattern
def safeResourceUse: Eru[String, String] = 
  openResource().flatMap { resource =>
    useResource(resource).ensure(Eru.effect(resource.close()))
  }

val resourceResult = safeResourceUse.unsafeRunSync()
// Closing Database
// resourceResult: String = "Using Database"
println(resourceResult)
// Using Database
```

### The `ensure` Pattern

```scala
val computation = Eru.effect {
  println("Doing important work...")
  "Work complete"
}
// computation: Eru[Throwable, String] = Effect(
//   org.ardaproject.eru.Eru$$$Lambda/0x000000000e86b888@5f4cbf15
// )

// Guaranteed cleanup regardless of success/failure
val withCleanup = computation.ensure(Eru.effect {
  println("Cleanup performed")
})
// withCleanup: Eru[Throwable, String] = Ensure(
//   source = Effect(org.ardaproject.eru.Eru$$$Lambda/0x000000000e86b888@5f4cbf15),
//   finalizer = org.ardaproject.eru.Eru$$Lambda/0x000000000ea37150@702c6250
// )

val ensureResult = withCleanup.unsafeRunSync()
// Doing important work...
// Cleanup performed
// ensureResult: String = "Work complete"
```

## Debugging and observability patterns

### Tapping into Program Flow

```scala
val debuggedProgram = Eru.succeed(42)
  .tap(value => Eru.effect(println(s"Debug: Processing $value")))
  .map(_ * 2)
  .tap(value => Eru.effect(println(s"Debug: Result is $value")))
// debuggedProgram: Eru[Throwable, Int] = Chain(
//   source = MapChain(
//     source = Effect(
//       org.ardaproject.eru.Eru$$$Lambda/0x000000000e86b888@571bee92
//     ),
//     f = scala.Function1$$Lambda/0x000000000e9a07e0@661d4b3d
//   ),
//   cont = Step(
//     f = org.ardaproject.eru.Eru$$Lambda/0x000000000ea377e8@488ebaac,
//     next = End()
//   )
// )

val debugResult = debuggedProgram.unsafeRunSync()
// Debug: Processing 42
// Debug: Result is 84
// debugResult: Int = 84
println(s"Final: $debugResult")
// Final: 84
```

### Timing Operations

```scala
def simulateWork(): Eru[Throwable, String] = Eru.effect {
  Thread.sleep(100) // Don't do this in real code - use TestClock for tests
  "Work done"
}

// Simple timing with manual measurement
val timedOperation = for {
  start  <- Eru.effect(System.currentTimeMillis())
  result <- simulateWork()
  end    <- Eru.effect(System.currentTimeMillis())
} yield s"Operation took ${end - start}ms: $result"
// timedOperation: Eru[Throwable, String] = Chain(
//   source = Effect(org.ardaproject.eru.Eru$$$Lambda/0x000000000e86b888@4e1420b),
//   cont = Step(
//     f = repl.MdocSession$MdocApp$$Lambda/0x000000000ea4ab70@760fd3ed,
//     next = End()
//   )
// )

// Note: This example uses Thread.sleep only for demonstration
// In real applications, use proper async operations
```

### Error Context with `mapError`

```scala
def parseNumber(s: String): Eru[String, Int] = 
  Eru.fromTry(scala.util.Try(s.toInt))
    .mapError(ex => s"Failed to parse '$s' as number: ${ex.getMessage}")

val parseResult = parseNumber("not-a-number").attempt.unsafeRunSync()
// parseResult: Result[String, Int] = Failure(
//   "Failed to parse 'not-a-number' as number: For input string: \"not-a-number\""
// )
println(parseResult)
// Failure(Failed to parse 'not-a-number' as number: For input string: "not-a-number")
```

## Advanced patterns

### Advanced Retry Pattern

```scala
def unreliableOperation(): Eru[String, String] = {
  if (scala.util.Random.nextDouble() > 0.7) 
    Eru.succeed("Success")
  else 
    Eru.fail("Temporary failure")
}

// A more sophisticated retry combinator that can be customized
def retryWithPolicy[E, A](
  operation: Eru[E, A],
  maxAttempts: Int,
  shouldRetry: E => Boolean = (_: E) => true
): Eru[E, A] = {
  def attempt(remaining: Int): Eru[E, A] = {
    if (remaining <= 0) {
      operation // Final attempt
    } else {
      operation.recoverWith { error =>
        if (shouldRetry(error)) {
          attempt(remaining - 1)
        } else {
          Eru.fail(error) // Don't retry this error
        }
      }
    }
  }
  attempt(maxAttempts - 1)
}

// Usage with different retry policies
val basicRetry = retryWithPolicy(unreliableOperation(), maxAttempts = 3)
// basicRetry: Eru[String, String] = RecoverWith(
//   source = Succeed("Success"),
//   pf = <function1>
// )

val selectiveRetry = retryWithPolicy(
  unreliableOperation(), 
  maxAttempts = 5,
  shouldRetry = {
    case "Temporary failure" => true
    case "Permanent error" => false
    case _ => true
  }
)
// selectiveRetry: Eru[String, String] = RecoverWith(
//   source = Succeed("Success"),
//   pf = <function1>
// )

val retryResult = basicRetry.attempt.unsafeRunSync()
// retryResult: Result[String, String] = Success("Success")
println(s"Retry result: $retryResult")
// Retry result: Success(Success)
```

This pattern shows how to build reusable combinators on Eru's primitives.

### Validation Accumulation Pattern

```scala
// For accumulating multiple validation errors, stay within the Eru effect system

def validateEmail(email: String): Eru[String, String] =
  if (email.contains("@")) Eru.succeed(email) else Eru.fail("Invalid email")

def validateUserAge(age: Int): Eru[String, Int] =
  if (age >= 18) Eru.succeed(age) else Eru.fail("Must be 18+")

def validateName(name: String): Eru[String, String] =
  if (name.nonEmpty) Eru.succeed(name) else Eru.fail("Name required")

// Collect all validation results, staying purely functional
def validateAll(email: String, age: Int, name: String): Eru[Nothing, List[String]] = {
  val validations: List[Eru[String, Any]] = List(
    validateEmail(email),
    validateUserAge(age),
    validateName(name)
  )

  // Convert all to attempts and collect results
  val allAttempts = validations.map(_.attempt)
  
  // Use collectAll to run all validations and collect only failures
  Eru.collectAll(allAttempts).map { results =>
    results.collect { 
      case org.ardaproject.eru.Result.Failure(error) => error 
    }
  }
}

// Now the entire operation stays within Eru
val allErrors = validateAll("invalid-email", 16, "").unsafeRunSync()
// allErrors: List[String] = List(
//   "Invalid email",
//   "Must be 18+",
//   "Name required"
// )
println(s"All validation errors: $allErrors")
// All validation errors: List(Invalid email, Must be 18+, Name required)
```

### Conditional execution patterns

```scala
def processNumber(n: Int): Eru[String, String] = {
  if (n > 100) {
    // Large number processing
    Eru.succeed(n).map(x => s"Large: $x")
  } else if (n > 0) {
    // Small positive number
    Eru.succeed(n).map(x => s"Small positive: $x")
  } else {
    // Handle negative or zero
    Eru.fail("Non-positive numbers not supported")
  }
}

val conditionalResults = List(150, 50, -10).map { n =>
  processNumber(n).attempt.unsafeRunSync()
}
// conditionalResults: List[Result[String, String]] = List(
//   Success("Large: 150"),
//   Success("Small positive: 50"),
//   Failure("Non-positive numbers not supported")
// )
conditionalResults.foreach(println)
// Success(Large: 150)
// Success(Small positive: 50)
// Failure(Non-positive numbers not supported)
```

## Testing patterns

### Creating Deterministic Tests

```scala
// Create programs that can be tested deterministically
def testableService(shouldSucceed: Boolean): Eru[String, Int] =
  if (shouldSucceed) Eru.succeed(42) else Eru.fail("Service error")

// Test success path
val successTest = testableService(true).unsafeRunSync()
// successTest: Int = 42
assert(successTest == 42)

// Test failure path  
val failureTest = testableService(false).attempt.unsafeRunSync()
// failureTest: Result[String, Int] = Failure("Service error")
failureTest match {
  case org.ardaproject.eru.Result.Failure("Service error") => println("✓ Failure test passed")
  case other => println(s"✗ Unexpected result: $other")
}
// ✓ Failure test passed
```

### Mocking External Dependencies

```scala
trait DatabaseService {
  def findUser(id: Int): Eru[String, String]
}

// Real implementation
class RealDatabaseService extends DatabaseService {
  def findUser(id: Int): Eru[String, String] = 
    Eru.effect(s"User-$id from database").mapError(_.getMessage)
}

// Test implementation  
class MockDatabaseService(responses: Map[Int, Either[String, String]]) extends DatabaseService {
  def findUser(id: Int): Eru[String, String] = 
    responses.get(id) match {
      case Some(Right(user)) => Eru.succeed(user)
      case Some(Left(error)) => Eru.fail(error)
      case None => Eru.fail("User not found")
    }
}

// Usage in tests
val mockDb = MockDatabaseService(Map(
  1 -> Right("Alice"),
  2 -> Left("Database error")
))
// mockDb: MockDatabaseService = repl.MdocSession$MdocApp$MockDatabaseService@64567a8a

val mockResult1 = mockDb.findUser(1).unsafeRunSync()
// mockResult1: String = "Alice"
val mockResult2 = mockDb.findUser(2).attempt.unsafeRunSync()
// mockResult2: Result[String, String] = Failure("Database error")
println(s"Mock success: $mockResult1")
// Mock success: Alice
println(s"Mock failure: $mockResult2")
// Mock failure: Failure(Database error)
```

## Performance patterns

### Map Fusion Optimization

```scala
// Multiple maps are automatically fused into a single transformation
val optimizedChain = Eru.succeed(10)
  .map(_ * 2)      // These three maps become
  .map(_ + 5)      // a single function:
  .map(_.toString) // x => ((x * 2) + 5).toString
// optimizedChain: Eru[Nothing, String] = Succeed("25")

val optimizedResult = optimizedChain.unsafeRunSync()
// optimizedResult: String = "25"
println(s"Optimized: $optimizedResult")
// Optimized: 25
```

### Stack-Safe Recursion

```scala
// Build large chains without stack overflow
def buildLargeChain(n: Int): Eru[Nothing, Int] = {
  (1 to n).foldLeft(Eru.succeed(0)) { (acc, i) =>
    acc.flatMap(current => Eru.succeed(current + i))
  }
}

val largeChainResult = buildLargeChain(1000).unsafeRunSync()
// largeChainResult: Int = 500500
println(s"Large chain sum: $largeChainResult")
// Large chain sum: 500500
```

## Key takeaways

The patterns that recur in Eru programs:

Ergonomic error handling: Use `.attempt.map(_.fold())` and `.fallback{}` instead of verbose pattern matching.

Composable recovery: Chain alternatives with `orElse` and handle specific errors with `recover`.

Safe resource management: Use `bracket` and `ensure` for guaranteed cleanup.

Performance by default: Map fusion and stack safety are automatic optimizations.

Testable by design: Create deterministic programs with dependency injection and controlled effects.

## What's next

With these patterns understood, you can build production systems with Eru. Chapter 7 covers resource management in depth, covering guaranteed cleanup and safe resource handling patterns.