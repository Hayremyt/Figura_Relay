package org.figurarelay;

import org.slf4j.Logger;
import com.mojang.logging.LogUtils;

/**
 * Figura Relay — companion mod for Figura 0.1.6 (MC 1.21.1).
 *
 * On the CLIENT (with Figura installed) it patches Figura's WebSocket
 * backend out via mixins and replaces it with avatar exchange
 * through the game server.
 *
 * On the SERVER (Figura not required) it acts as the relay: stores
 * avatars, broadcasts hashes and forwards pings.
 *
 * Wire protocol is identical to the previous fork setup, so old
 * fork clients/servers stay compatible (figura:hello, figura:relay_*).
 */
public class FiguraRelay {
    public static final String MOD_ID = "figura_relay";
    public static final String MOD_NAME = "Figura Relay";
    public static final Logger LOGGER = LogUtils.getLogger();

    /**
     * Content hash for avatar dedup, cache files and hash broadcasts.
     * SHA-256, first 16 hex chars (64 bits) — 32-bit Arrays.hashCode
     * collided too easily, which silently corrupted cached avatars.
     */
    public static String hash(byte[] data) {
        try {
            byte[] digest = java.security.MessageDigest.getInstance("SHA-256").digest(data);
            StringBuilder sb = new StringBuilder(16);
            for (int i = 0; i < 8; i++) {
                sb.append(Character.forDigit((digest[i] >> 4) & 0xF, 16));
                sb.append(Character.forDigit(digest[i] & 0xF, 16));
            }
            return sb.toString();
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 not available", e);
        }
    }
}
