package de.vptr.nucleus.app.fixture.npm;

import de.vptr.nucleus.app.fixture.apt.AptFixture;

/** The other half of {@link AptFixture}: a format that uses another. Never scanned as production code and never run. */
public final class NpmFixture {

    private NpmFixture() {
    }

    public static Object otherFormat() {
        return AptFixture.otherFormat();
    }
}
