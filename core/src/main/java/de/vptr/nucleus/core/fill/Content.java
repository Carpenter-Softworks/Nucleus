package de.vptr.nucleus.core.fill;

import java.io.IOException;
import java.nio.channels.FileChannel;

import de.vptr.nucleus.core.store.StoredBlob;

/**
 * A file that clients may read, as far as it is released.
 *
 * <p>
 * This is what keeps unverified content from being complete. A {@link BlobReader} hands out no byte beyond
 * {@link #released}, and there are two kinds of content. {@link Arriving} never releases the last bytes of the length
 * that clients were told. {@link Published} releases everything, but it takes a {@link StoredBlob}, which the store
 * returns only for content that it verified and published. So a client that has the end of the content has it from the
 * second kind, whatever failed and whenever.
 *
 * <p>
 * A fill that only descriptions asked for can end as {@link Arriving}. Its file is gone by then, so nothing but its
 * description is of use.
 */
sealed interface Content extends FillState permits Arriving, Published {

    /** What to tell a client. */
    Description description();

    /** How many bytes from the start a client may have. It never shrinks. */
    long released();

    /** Opens the file, for the caller to close. */
    FileChannel open() throws IOException;
}
