package org.taniwha.privacy;

import java.nio.file.Path;

public record DiscoveryDatasetVersion(Path path, String pathKey, String contentKey) {
    public static String fingerprint(Path path) throws java.io.IOException {
        try (var input = java.nio.file.Files.newInputStream(path)) {
            var digest = java.security.MessageDigest.getInstance("SHA-256");
            byte[] buffer = new byte[65536];
            int length;
            while ((length = input.read(buffer)) != -1) digest.update(buffer, 0, length);
            return java.util.HexFormat.of().formatHex(digest.digest());
        } catch (java.security.NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }
}
