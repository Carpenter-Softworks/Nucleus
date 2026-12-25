# Built by compose.yaml with the repository root as context, after `make install`.
# The Java build that .github/download_jdk.sh pins. What it says about Adoptium holds here too.
FROM eclipse-temurin:25.0.5.1_2-jre@sha256:daac5882d913911e9e6a8636545b89fa774963a97a2f18f57825d288246ff15a

# A new named volume takes owner and mode from this directory. Without it the volume belongs to root,
# and nucleus cannot write to its store.
RUN install -d -m 0700 -o 10001 -g 10001 /var/lib/nucleus

# The mode is set here, so that a strict umask of whoever built the jar cannot lock out user 10001.
COPY --chmod=0755 app/target/quarkus-app /opt/nucleus

USER 10001:10001
# The exec form makes Java process 1, so that it gets SIGTERM.
ENTRYPOINT ["java", "-jar", "/opt/nucleus/quarkus-run.jar"]
