package de.vptr.nucleus.e2e;

import org.testcontainers.images.ImagePullPolicy;
import org.testcontainers.utility.DockerImageName;

/**
 * The pull policy that {@code testcontainers.properties} names: no image is pulled by a test. It implements the
 * interface itself, since {@code AbstractImagePullPolicy} pulls an absent image before it asks its subclass. Public,
 * because Testcontainers creates it by its name.
 */
public final class NeverPull implements ImagePullPolicy {

    @Override
    public boolean shouldPull(final DockerImageName imageName) {
        return false;
    }
}
