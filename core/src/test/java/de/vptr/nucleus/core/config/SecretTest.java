package de.vptr.nucleus.core.config;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

class SecretTest {

    @Test
    void printsMask() {
        final var secret = new Secret("hunter2");
        assertEquals("hunter2", secret.reveal());
        assertEquals("***", secret.toString());
    }
}
