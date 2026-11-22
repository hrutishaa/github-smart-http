package io.github.hrutishaa.smarthttp.model;

/**
 * Refname rules from gitprotocol-common, plus a {@code refs/} prefix so a push
 * cannot escape the repository directory.
 */
public final class RefName {
    private RefName() {
    }

    public static boolean isValid(String name) {
        if (name == null || !name.startsWith("refs/")) {
            return false;
        }
        if (name.endsWith("/") || name.endsWith(".") || name.endsWith(".lock")) {
            return false;
        }
        if (name.contains("..") || name.contains("@{") || name.contains("//")) {
            return false;
        }
        String[] parts = name.split("/");
        if (parts.length < 2) {
            return false;
        }
        for (int i = 0; i < parts.length; i++) {
            String part = parts[i];
            if (part.isEmpty() || part.startsWith(".")) {
                return false;
            }
            for (int c = 0; c < part.length(); c++) {
                char ch = part.charAt(c);
                if (ch < 0x20 || ch == 0x7f) {
                    return false;
                }
                if (" ~^:?*[\\".indexOf(ch) >= 0) {
                    return false;
                }
            }
        }
        return true;
    }

    public static void check(String name) {
        if (!isValid(name)) {
            throw new IllegalArgumentException("invalid refname: " + name);
        }
    }
}
