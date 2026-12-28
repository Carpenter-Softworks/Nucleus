# Tycho for the end-to-end tests (ADR-32): Maven with a local repository that holds Tycho and every plugin it needs.
# `make e2e-images` builds it. The seed is the smallest project whose build fetches all of them. Maven checks each file
# against the checksum on Maven Central (-C); the versions are pinned by the seed's pom, and by Maven for its own plugins.
FROM maven:3.9.16-eclipse-temurin-25@sha256:93b8a14ea2f412782e4e842651273b4d903e35cc496284f178fbbe2d67d00976
COPY seed /opt/seed
RUN mvn -B -ntp -C -f /opt/seed/pom.xml -Dmaven.repo.local=/opt/repository verify
