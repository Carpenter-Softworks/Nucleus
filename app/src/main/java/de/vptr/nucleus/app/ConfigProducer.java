package de.vptr.nucleus.app;

import java.nio.file.Path;

import jakarta.enterprise.inject.Produces;
import jakarta.inject.Singleton;

import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

import de.vptr.nucleus.core.config.ConfigLoader;
import de.vptr.nucleus.core.config.NucleusConfig;
import io.quarkus.runtime.Startup;

/** Provides the content of the configuration file. It is loaded during the start, which an unusable file stops. */
public class ConfigProducer {

    private static final Logger LOG = Logger.getLogger(ConfigProducer.class);

    @Produces
    @Singleton
    @Startup
    NucleusConfig config(@ConfigProperty(name = "nucleus.config.file") final String file) {
        return ConfigLoader.load(Path.of(file), System.getenv(),
                warning -> LOG.warn(warning.replaceAll("[\r\n]", "?")));
    }
}
