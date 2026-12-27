package de.vptr.nucleus.core.parse;

import static java.nio.charset.StandardCharsets.ISO_8859_1;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/** Archives for tests, and ways to damage them. */
public final class Zips {

    private Zips() {
    }

    /** A ZIP of these entries, whose content is given as ISO 8859-1. */
    public static byte[] zip(final List<Map.Entry<String, String>> entries) throws IOException {
        final var bytes = new ByteArrayOutputStream();
        try (var zip = new ZipOutputStream(bytes)) {
            for (final var entry : entries) {
                zip.putNextEntry(new ZipEntry(entry.getKey()));
                zip.write(entry.getValue().getBytes(ISO_8859_1));
            }
        }
        return bytes.toByteArray();
    }

    /** Empty entries named by their number. */
    static List<Map.Entry<String, String>> numbered(final int count) {
        final var entries = new ArrayList<Map.Entry<String, String>>();
        for (var i = 0; i < count; i++) {
            entries.add(Map.entry(Integer.toString(i), ""));
        }
        return entries;
    }

    /** Where the directory at the end starts. */
    static int directory(final byte[] zip) {
        return new String(zip, ISO_8859_1).indexOf("PK\1\2");
    }

    /**
     * Changes the first letter of an entry's name. {@link ZipOutputStream} refuses to write two entries of one name, so
     * the name in the local header is patched. It is found by its place: at some times of day a header's time holds the
     * letter too. Entries count from 0.
     */
    static byte[] renamed(final byte[] zip, final int entry, final char letter) {
        zip[nth(zip, "PK\3\4", entry) + ZipEntry.LOCHDR] = (byte) letter;
        return zip;
    }

    /** Changes the checksum that follows an entry's data. Entries count from 0. */
    public static byte[] wrongChecksum(final byte[] zip, final int entry) {
        zip[nth(zip, "PK\7\10", entry) + 4]++;
        return zip;
    }

    private static int nth(final byte[] zip, final String signature, final int index) {
        final var text = new String(zip, ISO_8859_1);
        var at = text.indexOf(signature);
        for (var i = 0; i < index; i++) {
            at = text.indexOf(signature, at + 1);
        }
        return at;
    }
}
