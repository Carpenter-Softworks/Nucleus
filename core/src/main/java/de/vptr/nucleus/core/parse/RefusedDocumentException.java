package de.vptr.nucleus.core.parse;

import de.vptr.nucleus.core.digest.RefusedContentException;

/**
 * What this package refuses to read. The text is fixed here and names the reason. It never holds anything from the
 * document, so it may be logged. There is no cause, since a parser's message can quote the document.
 */
public final class RefusedDocumentException extends RefusedContentException {

    private static final long serialVersionUID = 1L;

    RefusedDocumentException(final String text) {
        super(text);
    }
}
