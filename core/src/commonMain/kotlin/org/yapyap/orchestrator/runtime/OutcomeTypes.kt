package org.yapyap.orchestrator.runtime

/**
 * Outcome of a GUI-facing call that changes something and returns nothing. Domain refusals are values carrying the
 * service's own refusal vocabulary [R]; infrastructure failures throw.
 */
public sealed interface Outcome<out R> {
    /** The change is written (and folded locally); the other devices and accounts receive it by push or sync. */
    public data object Published : Outcome<Nothing>

    /** Refused before any write — nothing appended, nothing broadcast. */
    public data class Refused<out R>(val reason: R) : Outcome<R>
}

/** Outcome of a GUI-facing call that creates something: the new thing, or the refusal [R] before any write. */
public sealed interface CreateResult<out T, out R> {
    public data class Created<out T>(val value: T) : CreateResult<T, Nothing>

    public data class Refused<out R>(val reason: R) : CreateResult<Nothing, R>
}
