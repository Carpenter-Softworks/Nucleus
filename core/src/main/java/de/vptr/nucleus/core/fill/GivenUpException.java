package de.vptr.nucleus.core.fill;

import java.io.IOException;
import java.io.Serial;

/**
 * A fill was given up because everyone had left while it waited for a place, or everyone who had asked for nothing but
 * its description. No request sees this, since nobody waited for the fill any more.
 */
final class GivenUpException extends IOException {

    @Serial
    private static final long serialVersionUID = 1L;
}
