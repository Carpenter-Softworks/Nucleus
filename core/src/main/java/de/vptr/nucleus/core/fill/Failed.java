package de.vptr.nucleus.core.fill;

import java.io.IOException;

/** The fill is over without content. */
record Failed(IOException cause) implements FillState {
}
