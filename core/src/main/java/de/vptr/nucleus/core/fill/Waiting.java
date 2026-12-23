package de.vptr.nucleus.core.fill;

/** Nothing to read yet: the fill waits for its place or its upstream, or the content has no declared length. */
record Waiting() implements FillState {
}
