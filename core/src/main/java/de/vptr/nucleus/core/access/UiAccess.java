package de.vptr.nucleus.core.access;

/** What {@link UiRules} says about a request: it may see the UI, or it is refused. */
public sealed interface UiAccess permits UiPass, Refusal {
}
