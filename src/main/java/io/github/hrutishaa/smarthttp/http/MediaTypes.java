package io.github.hrutishaa.smarthttp.http;

/** Content types from gitprotocol-http. No charset parameter: Git matches the type exactly. */
public final class MediaTypes {
    public static final String UPLOAD_ADVERTISEMENT = "application/x-git-upload-pack-advertisement";
    public static final String UPLOAD_REQUEST = "application/x-git-upload-pack-request";
    public static final String UPLOAD_RESULT = "application/x-git-upload-pack-result";
    public static final String RECEIVE_ADVERTISEMENT = "application/x-git-receive-pack-advertisement";
    public static final String RECEIVE_REQUEST = "application/x-git-receive-pack-request";
    public static final String RECEIVE_RESULT = "application/x-git-receive-pack-result";

    private MediaTypes() {
    }

    public static boolean matches(String actual, String expected) {
        if (actual == null) {
            return false;
        }
        String trimmed = actual.trim();
        return trimmed.equals(expected) || trimmed.startsWith(expected + ";");
    }
}
