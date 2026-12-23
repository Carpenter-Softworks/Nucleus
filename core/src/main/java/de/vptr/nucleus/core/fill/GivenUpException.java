package de.vptr.nucleus.core.fill;

import java.io.IOException;
import java.io.Serial;

/** A fill was given up while it waited for a place. No request sees this, since nobody waited for the fill any more. */
final class GivenUpException extends IOException {

    @Serial
    private static final long serialVersionUID = 1L;
}
