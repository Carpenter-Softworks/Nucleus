package de.vptr.nucleus.core.store;

import java.io.IOException;
import java.io.Serial;

/**
 * The store has no room for the content now, because of running downloads or a full disk. Room may come back, unlike
 * for content that is larger than a limit.
 */
public final class StoreFullException extends IOException {

    @Serial
    private static final long serialVersionUID = 1L;

    StoreFullException(final String message) {
        super(message);
    }
}
