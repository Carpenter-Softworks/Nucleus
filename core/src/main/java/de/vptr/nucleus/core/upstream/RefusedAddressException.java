package de.vptr.nucleus.core.upstream;

import java.io.Serial;
import java.net.UnknownHostException;

/** A name leads to an address that nucleus does not connect to. The resolver may throw no other type of exception. */
final class RefusedAddressException extends UnknownHostException {

    @Serial
    private static final long serialVersionUID = 1L;

    RefusedAddressException(final String message) {
        super(message);
    }
}
