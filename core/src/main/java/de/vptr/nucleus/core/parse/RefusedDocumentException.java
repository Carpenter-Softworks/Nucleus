package de.vptr.nucleus.core.parse;

import java.io.IOException;

/**
 * A document or an archive that this package refuses. The text is fixed here and names the reason. It never holds
 * anything from the document, so it may be logged. There is no cause, since a parser's message can quote the document.
 */
public final class RefusedDocumentException extends IOException {

    private static final long serialVersionUID = 1L;

    RefusedDocumentException(final String text) {
        super(text);
    }
}
