package de.vptr.nucleus.core.store;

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
}
