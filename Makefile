PROJECT      := nucleus
JAVA_VERSION := 25
MODULES      := core app e2e
FRONTEND_DIR :=
DEVKIT := $(shell ./devkitw path)
ifeq ($(DEVKIT),)
$(error devkitw failed; see its message above)
endif
include .devkit/make/common.mk
include .devkit/make/java-maven.mk

# The artifacts that Maven resolves, checked against the lists of their SHA-256 (ADR-14).
.PHONY: closure closure-record

closure: ## Build the application, and fail on an artifact with another checksum than listed, or none
	@scripts/closure.sh verify

closure-record: ## Record the checksums that devkit's list lacks, after a dependency changed
	@scripts/closure.sh record

# End-to-end tests with real clients (ADR-32). e2e-images is the only step that pulls or builds images.
# install builds the application that the tests start; CI skips it with
# `make -o install e2e` right after `make test`, which built it. The property goes on the
# sub-make's command line: there it also outlasts a MAVEN_ARGS given on make's own.
.PHONY: e2e e2e-images

e2e-images: ## Pull the images of the end-to-end tests that this machine lacks, and build those that are built here
	docker compose -f e2e/compose.images.yaml pull --policy missing --ignore-buildable
	docker compose -f e2e/compose.images.yaml build

e2e: e2e-images install ## Build the application, then run the end-to-end tests
	$(MAKE) test ONLY=e2e MAVEN_ARGS="$(MAVEN_ARGS) -De2e.skipITs=false"
