# The p2 director for the end-to-end tests (ADR-32), which no image has. `make e2e-images` builds it. The director is
# the one of the Equinox starter kit, the smallest archive that Eclipse publishes with it. Its host keeps every release.
FROM eclipse-temurin:25.0.5.1_2-jre@sha256:daac5882d913911e9e6a8636545b89fa774963a97a2f18f57825d288246ff15a
ADD --checksum=sha256:11387866c9b2155dc990bffb1e2c5300c5f62a5654e171d4f6217b898b649ad8 https://archive.eclipse.org/equinox/drops/R-4.42-202611252300/EclipseRT-OSGi-StarterKit-4.42-linux-gtk-x86_64.tar.gz /tmp/kit.tar.gz
# The kit is made for its console, so it starts none of the four bundles that an application needs. DirectorClient sets
# the two properties that it needs besides. Only Java code of the kit is run, so it fits every architecture.
RUN tar -xzf /tmp/kit.tar.gz -C /opt \
    && rm /tmp/kit.tar.gz \
    && sed -E -i 's/((equinox\.app|equinox\.registry|equinox\.p2\.core|felix\.scr)_[^@,]*@4)/\1\\:start/g' /opt/rt/configuration/config.ini \
    && test "$(grep -oE '@4\\:start' /opt/rt/configuration/config.ini | wc -l)" = 4
