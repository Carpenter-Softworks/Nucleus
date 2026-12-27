package de.vptr.nucleus.core.oci;

/** The errors with which a registry answers, as the OCI distribution specification names them. */
public enum OciError {
    UNAUTHORIZED("authentication required"), DENIED("requested access to the resource is denied"),
    MANIFEST_UNKNOWN("manifest unknown"), BLOB_UNKNOWN("blob unknown to registry"),
    NAME_UNKNOWN("repository name not known to registry");

    private final String json;

    /** The message holds no character that JSON escapes. */
    OciError(final String message) {
        this.json = "{\"errors\":[{\"code\":\"" + this.name() + "\",\"message\":\"" + message + "\"}]}";
    }

    /** The error document with this one error. */
    public String json() {
        return this.json;
    }
}
