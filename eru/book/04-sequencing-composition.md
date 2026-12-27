# Chapter 4: Sequencing and composition

After learning to create individual Eru programs, the next step is combining them into larger computations. This chapter covers Eru's composition operators and when to use each one.

## The composition toolbox

Eru provides several operators for combining programs, each optimized for different patterns:

> A note on imports
> All the core functions and extension methods you see, like `.flatMap`, `.map`, and `Eru.succeed`, are made available through a single, convenient import:
> ```scala
> import org.ardaproject.eru.prelude.*
> ```
> This object is the single entry point to the Eru API.

### map: transforming success values

Use `map` when you want to transform the successful result without introducing new effects or failures:

```scala
import org.ardaproject.eru.prelude.*

val number = Eru.succeed(42)
// number: Eru[Nothing, Int] = Succeed(42)

// Transform the value inside
val doubled = number.map(_ * 2)
// doubled: Eru[Nothing, Int] = Succeed(84)
val stringified = doubled.map(_.toString)
// stringified: Eru[Nothing, String] = Succeed("84")
val decorated = stringified.map(s => s"Result: $s")
// decorated: Eru[Nothing, String] = Succeed("Result: 84")

val final1 = decorated.unsafeRunSync()
// final1: String = "Result: 84"
println(final1)
// Result: 84

// Chain them together  
val chained = Eru.succeed(42)
  .map(_ * 2)
  .map(_.toString)
  .map(s => s"Result: $s")
// chained: Eru[Nothing, String] = Succeed("Result: 84")

val final2 = chained.unsafeRunSync()
// final2: String = "Result: 84"
println(final2)
// Result: 84
```

Key insight: `map` never changes the error type. If the original program fails, `map` operations are skipped.

### flatMap: chaining dependent computations

Use `flatMap` when the next computation depends on the result of the current one, or when you need to introduce new effects:

```scala
def fetchUser(id: Int): Eru[String, String] = 
  if (id > 0) Eru.succeed(s"User-$id") else Eru.fail("Invalid ID")

def fetchUserProfile(userName: String): Eru[String, String] =
  Eru.succeed(s"Profile for $userName")

// Chain dependent operations
val userProfile = fetchUser(123).flatMap { user =>
  fetchUserProfile(user)
}
// userProfile: Eru[String, String] = Succeed("Profile for User-123")

val profile = userProfile.unsafeRunSync()
// profile: String = "Profile for User-123"
println(profile)
// Profile for User-123

// Error propagation with flatMap
val invalidProfile = fetchUser(-1).flatMap { user =>
  fetchUserProfile(user)
}
// invalidProfile: Eru[String, String] = Chain(
//   source = Fail("Invalid ID"),
//   cont = Step(
//     f = repl.MdocSession$MdocApp$$Lambda/0x00000000329bc000@5eec7108,
//     next = End()
//   )
// )

val errorResult = invalidProfile.attempt.unsafeRunSync()
// errorResult: Result[String, String] = Failure("Invalid ID")
println(s"Error result: $errorResult")
// Error result: Failure(Invalid ID)
```

Key insight: `flatMap` lets errors from any step propagate through the chain.

### For-comprehensions: sequential composition

For-comprehensions are syntactic sugar over `flatMap` and make sequential operations readable:

```scala
def validateEmail(email: String): Eru[String, String] =
  if (email.contains("@")) Eru.succeed(email) else Eru.fail("Invalid email")

def validateAge(age: Int): Eru[String, Int] =
  if (age >= 0 && age <= 150) Eru.succeed(age) else Eru.fail("Invalid age")

def createUser(email: String, age: Int): Eru[String, String] = for {
  validEmail <- validateEmail(email)
  validAge   <- validateAge(age)
  user       <- Eru.succeed(s"User($validEmail, $validAge)")
} yield user

val validUser = createUser("alice@example.com", 25).unsafeRunSync()
// validUser: String = "User(alice@example.com, 25)"
println(validUser)
// User(alice@example.com, 25)

val invalidUser = createUser("not-an-email", 25).attempt.unsafeRunSync()
// invalidUser: Result[String, String] = Failure("Invalid email")
println(s"Invalid: $invalidUser")
// Invalid: Failure(Invalid email)
```

### zip: combining two computations

Use `zip` when you want to combine the results of two computations. `zip` evaluates the left side first, then the right:

```scala
val leftSide = Eru.succeed("Hello")
// leftSide: Eru[Nothing, String] = Succeed("Hello")
val rightSide = Eru.succeed(42)
// rightSide: Eru[Nothing, Int] = Succeed(42)

val combined = leftSide.zip(rightSide)
// combined: Eru[Nothing, Tuple2[String, Int]] = Zip(
//   left = Succeed("Hello"),
//   right = Succeed(42)
// )
val tuple = combined.unsafeRunSync()
// tuple: Tuple2[String, Int] = ("Hello", 42)
println(s"Combined: $tuple")
// Combined: (Hello,42)

// zip and then map for custom combination
val customCombined = leftSide.zip(rightSide).map { (str, num) =>
  s"$str + $num = ${str.length + num}"
}
// customCombined: Eru[Nothing, String] = MapChain(
//   source = Zip(left = Succeed("Hello"), right = Succeed(42)),
//   f = repl.MdocSession$MdocApp$$Lambda/0x00000000329be568@79c5675c
// )

val custom = customCombined.unsafeRunSync()
// custom: String = "Hello + 42 = 47"
println(custom)
// Hello + 42 = 47
```

Key insight: `zip` fails if either side fails. For genuinely parallel evaluation, use `zipPar` (Chapter 10); `zip` runs the two sides sequentially.

## Performance optimizations

Eru applies several optimizations to make composition fast:

### Map fusion

Multiple `map` operations are fused into a single transformation:

```scala
// This becomes a single function: x => ((x * 2) + 1).toString
val fused = Eru.succeed(10)
  .map(_ * 2)  // Step 1
  .map(_ + 1)  // Step 2  
  .map(_.toString) // Step 3
// fused: Eru[Nothing, String] = Succeed("21")

val fusedResult = fused.unsafeRunSync()
// fusedResult: String = "21"
println(s"Fused result: $fusedResult")
// Fused result: 21
```

### Right association

FlatMap chains are automatically right-associated for stack safety:

```scala
def buildChain(n: Int): Eru[Nothing, Int] = {
  // The interpreter keeps continuation chains right-associated for stack safety
  (1 to n).foldLeft(Eru.succeed(0)) { (acc, i) =>
    acc.flatMap(current => Eru.succeed(current + i))
  }
}

val bigChain = buildChain(100).unsafeRunSync()
// bigChain: Int = 5050
println(s"Chain result: $bigChain")
// Chain result: 5050
```

### Short-circuit evaluation

Operations stop as soon as a failure is encountered:

```scala
val earlyFailure = Eru.fail("Early error")
  .map(_ => println("This won't print"))
  .map(_ => println("Neither will this"))
  .flatMap(_ => Eru.succeed("Never reached"))
// earlyFailure: Eru[String, String] = Chain(
//   source = MapChain(
//     source = Fail("Early error"),
//     f = scala.Function1$$Lambda/0x00000000329c2000@639f7da3
//   ),
//   cont = Step(
//     f = repl.MdocSession$MdocApp$$Lambda/0x00000000329c5818@63108157,
//     next = End()
//   )
// )

val earlyResult = earlyFailure.attempt.unsafeRunSync()
// earlyResult: Result[String, String] = Failure("Early error")
println(s"Early failure: $earlyResult")
// Early failure: Failure(Early error)
```

## When to use each combinator

Here's a decision tree for choosing the right combinator:

### Use map when
- Transforming values without adding effects
- The transformation cannot fail
- You want optimized performance for pure transformations

```scala
// Good uses of map
val calculations = Eru.succeed(5)
  .map(_ * 2)           // Pure transformation
  .map(Math.sqrt(_))    // Pure function
  .map(_.toInt)         // Type conversion
// calculations: Eru[Nothing, Int] = Succeed(3)
```

### Use flatMap when
- The next operation depends on the previous result
- You need to introduce new effects or error conditions
- Chaining operations that can fail

```scala
def divide(a: Int, b: Int): Eru[String, Double] =
  if (b != 0) Eru.succeed(a.toDouble / b) else Eru.fail("Division by zero")

// Good use of flatMap - dependent operations
val calculation = Eru.succeed(10).flatMap { x =>
  divide(x, 2).flatMap { result =>
    if (result > 2) Eru.succeed(result) else Eru.fail("Too small")
  }
}
// calculation: Eru[String, Double] = Succeed(5.0)
```

### Use zip when
- Combining independent computations
- Both results are needed for the final result

The two sides run sequentially, so `zip` suits cheap computations. For parallel evaluation, use `zipPar` (Chapter 10).

```scala  
// Independent operations that can be combined
val config = Eru.succeed("production")
// config: Eru[Nothing, String] = Succeed("production")
val version = Eru.succeed("1.0.0")
// version: Eru[Nothing, String] = Succeed("1.0.0")

val appInfo = config.zip(version).map { (env, ver) =>
  s"App running in $env environment, version $ver"
}
// appInfo: Eru[Nothing, String] = MapChain(
//   source = Zip(left = Succeed("production"), right = Succeed("1.0.0")),
//   f = repl.MdocSession$MdocApp$$Lambda/0x00000000329c1000@7e590446
// )
```

## Advanced composition patterns

### Conditional execution

```scala
def processBasedOnCondition(x: Int): Eru[String, String] = {
  if (x > 10) {
    Eru.succeed(x).map(n => s"Large number: $n")
  } else {
    Eru.succeed(x).flatMap(n => 
      if (n < 0) Eru.fail("Negative not allowed") 
      else Eru.succeed(s"Small number: $n")
    )
  }
}

val largeResult = processBasedOnCondition(15).unsafeRunSync()
// largeResult: String = "Large number: 15"
val smallResult = processBasedOnCondition(5).unsafeRunSync()
// smallResult: String = "Small number: 5"
println(s"Large: $largeResult")
// Large: Large number: 15
println(s"Small: $smallResult")
// Small: Small number: 5
```

### Nested computations

```scala
case class Config(dbUrl: String, timeout: Int)
case class Connection(url: String)

def loadConfig(): Eru[String, Config] = 
  Eru.succeed(Config("jdbc:postgresql://localhost", 30))

def connect(config: Config): Eru[String, Connection] =
  Eru.succeed(Connection(config.dbUrl))

def query(conn: Connection): Eru[String, List[String]] =
  Eru.succeed(List("user1", "user2", "user3"))

// Nested composition with for-comprehension
val result = for {
  config     <- loadConfig()
  connection <- connect(config)
  users      <- query(connection)
} yield users
// result: Eru[String, List[String]] = Succeed(List("user1", "user2", "user3"))

val users = result.unsafeRunSync()
// users: List[String] = List("user1", "user2", "user3")
println(s"Users: $users")
// Users: List(user1, user2, user3)
```

## Error propagation in composition

Errors flow through composition in a specific way:

```scala
val step1 = Eru.succeed(10)
// step1: Eru[Nothing, Int] = Succeed(10)
val step2 = Eru.fail("Something went wrong") 
// step2: Eru[String, Nothing] = Fail("Something went wrong")
val step3 = Eru.succeed("Final step")
// step3: Eru[Nothing, String] = Succeed("Final step")

// Error in the middle stops the chain
val errorChain = for {
  a <- step1
  b <- step2  // This fails
  c <- step3  // Never reached
} yield (a, b, c)
// errorChain: Eru[String, Tuple3[Int, Nothing, String]] = Chain(
//   source = Fail("Something went wrong"),
//   cont = Step(
//     f = repl.MdocSession$MdocApp$$Lambda/0x00000000329ca4b8@48189146,
//     next = End()
//   )
// )

val errorChainResult = errorChain.attempt.unsafeRunSync()
// errorChainResult: Result[String, Tuple3[Int, Nothing, String]] = Failure(
//   "Something went wrong"
// )
println(s"Chain with error: $errorChainResult")
// Chain with error: Failure(Something went wrong)
```

## Key takeaways

Understanding composition is important for effective Eru programming:

Foundational correctness: composition preserves safety. If any step fails, the whole chain fails safely.

Ergonomic design: for-comprehensions make complex sequential logic read like imperative code.

Guided correctness: the type system prevents composing incompatible operations.

Transparent runtime: the structure of your composition reflects execution order.

## What's next

Chapter 5 covers error handling: the `E` in `Eru[E, A]`. Recovery from failures, error accumulation, and applications that handle error conditions gracefully.