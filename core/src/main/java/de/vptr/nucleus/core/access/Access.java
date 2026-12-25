package de.vptr.nucleus.core.access;

/** What {@link AccessRules} says about a request: it may read the repository, or it is refused. */
public sealed interface Access permits Grant, Refusal {
}
