package no.rosbach.pass.core

/** Stand-in for KEEP-0462 `T | E`. Migrate: Outcome<T, E> → T | E, Ok(v) → v, Err(e) → e, e.err() → e. */
sealed interface Outcome<out T, out E : Any> {
    data class Ok<out T>(val value: T) : Outcome<T, Nothing>
    data class Err<out E : Any>(val error: E) : Outcome<Nothing, E>
}

/** Wraps a value as a success. KEEP: the value itself. */
fun <T> T.ok(): Outcome<T, Nothing> = Outcome.Ok(this)

/** Wraps an error value as a failure. KEEP: the error itself. */
fun <E : Any> E.err(): Outcome<Nothing, E> = Outcome.Err(this)

/**
 * Returns the value, or the result of [onError] for an error. Inline, so `return` in [onError] returns from the
 * caller: `val x = call().ifError { return it.err() }`. KEEP: `ifError`.
 */
inline fun <T, E : Any> Outcome<T, E>.ifError(onError: (E) -> T): T = when (this) {
    is Outcome.Ok -> value
    is Outcome.Err -> onError(error)
}

/**
 * Returns the value, or throws [UnhandledErrorException] for an error. For tests and app entry points only;
 * production code in core/crypto/card never calls it. KEEP: `throwIfError`.
 */
fun <T, E : Any> Outcome<T, E>.throwIfError(): T = when (this) {
    is Outcome.Ok -> value
    is Outcome.Err -> throw UnhandledErrorException(error)
}

/** Transforms the value; errors pass through. KEEP: `|.`. */
inline fun <T, R, E : Any> Outcome<T, E>.map(transform: (T) -> R): Outcome<R, E> = when (this) {
    is Outcome.Ok -> Outcome.Ok(transform(value))
    is Outcome.Err -> this
}

/** Chains a fallible step; errors pass through. KEEP: `|.` chain. */
inline fun <T, R, E : Any> Outcome<T, E>.andThen(transform: (T) -> Outcome<R, E>): Outcome<R, E> = when (this) {
    is Outcome.Ok -> transform(value)
    is Outcome.Err -> this
}

/** Runs [action] for an error (zeroing, logging) and returns the receiver unchanged. */
inline fun <T, E : Any> Outcome<T, E>.onError(action: (E) -> Unit): Outcome<T, E> {
    if (this is Outcome.Err) action(error)
    return this
}

/**
 * Thrown by [throwIfError]. The message is the error's class name only, so no error property (which may carry
 * entry names or details) leaks into logs or stack traces.
 */
class UnhandledErrorException(val error: Any) : RuntimeException(error::class.simpleName ?: "error")
