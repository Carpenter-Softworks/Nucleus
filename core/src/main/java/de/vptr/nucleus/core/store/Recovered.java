package de.vptr.nucleus.core.store;

import java.util.Locale;

/**
 * What {@link BlobStore#open} removed. No file and no content is counted twice.
 *
 * @param temporary
 *            files deleted from {@code staging}: content that never reached the blob directory
 * @param unreferenced
 *            blob files deleted whose content no entry referred to
 * @param damaged
 *            contents whose entries were removed because the file was missing or not of the recorded size; a file of
 *            the wrong size is deleted too and counts here only
 */
public record Recovered(int temporary, int unreferenced, int damaged) {

    public static final Recovered NOTHING = new Recovered(0, 0, 0);
    /** What was removed, for the log and the status page: a format that takes the three numbers in their order. */
    public static final String WORDS = "%d temporary files, %d files that no entry referred to, and the entries of %d "
            + "contents whose file was missing or of another size";

    /** {@link #WORDS} with these numbers. */
    public String inWords() {
        return String.format(Locale.ROOT, WORDS, this.temporary, this.unreferenced, this.damaged);
    }
}
