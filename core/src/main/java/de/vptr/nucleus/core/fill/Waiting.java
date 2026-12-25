package de.vptr.nucleus.core.fill;

/**
 * Nothing to read or to describe yet: the fill waits for its place or its upstream, or the content has no declared
 * length or one of at most {@link Arriving#HOLD_BACK} bytes.
 */
record Waiting() implements FillState {
}
