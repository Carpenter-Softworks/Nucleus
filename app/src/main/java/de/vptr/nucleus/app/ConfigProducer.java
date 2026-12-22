package de.vptr.nucleus.app;

import java.nio.file.Path;

import jakarta.enterprise.inject.Produces;
import jakarta.inject.Singleton;

import org.eclipse.microprofile.config.inject.ConfigProperty;

import de.vptr.nucleus.core.config.ConfigLoader;
import de.vptr.nucleus.core.config.NucleusConfig;
import io.quarkus.runtime.Startup;

/** Provides the content of the configuration file. It is loaded during the start, which an unusable file stops. */
public class ConfigProducer {

    @Produces
    @Singleton
    @Startup
    NucleusConfig config(@ConfigProperty(name = "nucleus.config.file") final String file) {
        return ConfigLoader.load(Path.of(file), System.getenv());
    }
}
