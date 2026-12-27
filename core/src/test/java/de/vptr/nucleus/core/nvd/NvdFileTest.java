package de.vptr.nucleus.core.nvd;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

class NvdFileTest {

    @ParameterizedTest
    @CsvSource({ "nvdcve-2.0-modified.meta, true, nvdcve-2.0-modified.meta",
            "nvdcve-2.0-modified.json.gz, false, nvdcve-2.0-modified.meta",
            "nvdcve-2.0-2002.meta, true, nvdcve-2.0-2002.meta", "nvdcve-2.0-2024.json.gz, false, nvdcve-2.0-2024.meta",
            "nvdcve-2.0-2099.json.gz, false, nvdcve-2.0-2099.meta" })
    void servesFeedAndMeta(final String path, final boolean isMeta, final String meta) {
        final var file = NvdFile.of(path).orElseThrow();

        assertEquals(path, file.path());
        assertEquals(isMeta, file.isMeta());
        assertEquals(new NvdFile(meta), file.meta());
        assertEquals(isMeta ? new NvdFile(path.replace(".meta", ".json.gz")) : file, file.feed());
    }

    @ParameterizedTest
    @ValueSource(strings = { "", "cache.properties", "nvdcve-2.0-recent.meta", "nvdcve-2.0-recent.json.gz",
            "nvdcve-modified.meta", "nvdcve-2.0-2024.json", "nvdcve-2.0-2024.json.zip", "nvdcve-2.0-1999.meta",
            "nvdcve-2.0-202.meta", "nvdcve-2.0-20245.meta", "nvdcve-2x0-2024.meta", "/nvdcve-2.0-2024.meta",
            "feeds/nvdcve-2.0-2024.meta", "nvdcve-2.0-2024.meta/", "nvdcve-2.0-2024.json.gz/2026-12-25T08:02:30Z",
            "NVDCVE-2.0-2024.meta", "nvdcve-2.0-Modified.meta", "nvdcve-2.0-2024.META", "nvdcve-2.0-2024.meta\n" })
    void servesNothingElse(final String path) {
        assertFalse(NvdFile.of(path).isPresent());
        assertThrows(IllegalArgumentException.class, () -> new NvdFile(path));
    }
}
