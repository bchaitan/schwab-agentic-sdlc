package dev.agentic.sdlc.util;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/** Content hashing for artifacts and the audit chain. */
public final class Hashing {
    /** Not instantiable: static members only. */
    private Hashing() {}

    /**
     * @param s text to hash (UTF-8)
     * @return lowercase hex SHA-256 digest
     */
    public static String sha256(String s) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(md.digest(s.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * @param hash full hex hash, may be {@code null}
     * @return the first 12 characters for display, or "-" when absent
     */
    public static String short12(String hash) {
        return hash == null ? "-" : hash.substring(0, Math.min(12, hash.length()));
    }
}
