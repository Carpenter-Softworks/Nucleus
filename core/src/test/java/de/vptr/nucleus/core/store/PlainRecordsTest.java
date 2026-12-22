package de.vptr.nucleus.core.store;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;

import org.junit.jupiter.api.Test;

import de.vptr.nucleus.core.digest.Digest;
import de.vptr.nucleus.core.digest.DigestAlgorithm;
import de.vptr.nucleus.core.digest.Verification;

/** The records that check nothing themselves. */
class PlainRecordsTest {

    @Test
    void resourceCarriesItsParts() {
        final var key = new ResourceKey("r", "u", "p");
        final var resource = new Resource(key, true, Verification.CORRUPTION_CHECKED);
        assertEquals(key, resource.key());
        assertTrue(resource.immutable());
        assertEquals(Verification.CORRUPTION_CHECKED, resource.minimum());
    }

    @Test
    void storedBlobCarriesItsParts() {
        final var sha256 = new Digest(DigestAlgorithm.SHA256, "00".repeat(32));
        final var entry = new CacheEntry(sha256, 1, Verification.VERIFIED);
        final var blob = new StoredBlob(entry, Path.of("blob"));
        assertEquals(entry, blob.entry());
        assertEquals(Path.of("blob"), blob.file());
    }
}
