package org.levimc.launcher.mcp;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Locale;

/**
 * Bearer-token and peer check for the MCP endpoint.
 *
 * <p>The token comes from {@link McpServerManager} (generated once and stored in the MCP
 * preferences). Comparisons use {@link MessageDigest#isEqual(byte[], byte[])} so a wrong token
 * cannot be guessed from response timing. Requests are limited to loopback unless the user
 * turned on the LAN switch.</p>
 */
public final class McpAuth {

    /** Outcome of one authorization check. */
    public enum Decision {
        /** Peer and token are acceptable. */
        ALLOW,
        /** Peer is loopback (or LAN is enabled) but the token is missing or wrong. */
        UNAUTHORIZED,
        /** Peer is outside the allowed network boundary. */
        REMOTE_FORBIDDEN
    }

    private final McpServerManager manager;

    McpAuth(McpServerManager manager) {
        this.manager = manager;
    }

    /** Full check for {@code POST /mcp}: network boundary first, then the bearer token. */
    public Decision check(String remoteAddress, String authorizationHeader) {
        if (!remoteAllowed(remoteAddress)) return Decision.REMOTE_FORBIDDEN;
        String provided = bearerToken(authorizationHeader);
        if (provided == null) return Decision.UNAUTHORIZED;
        return constantTimeEquals(provided, manager.getBearerToken()) ? Decision.ALLOW : Decision.UNAUTHORIZED;
    }

    /** Whether the peer may talk to the listener at all (loopback, or LAN when enabled). */
    public boolean remoteAllowed(String remoteAddress) {
        if (manager.isLanEnabled()) return true;
        return isLoopback(remoteAddress);
    }

    /** True for IPv4/IPv6 loopback literals, including the unspecified-address sockaddr forms. */
    public static boolean isLoopback(String address) {
        if (address == null) return false;
        String value = address.trim().toLowerCase(Locale.US);
        if (value.isEmpty()) return false;
        // Ktor can report "host:port" or an IPv6 literal in brackets.
        int colon = value.lastIndexOf(':');
        if (colon > 0 && value.indexOf(':') == colon) value = value.substring(0, colon);
        if (value.startsWith("[")) {
            int end = value.indexOf(']');
            if (end > 1) value = value.substring(1, end);
        }
        if (value.startsWith("::ffff:")) value = value.substring(7);
        return "127.0.0.1".equals(value)
                || "::1".equals(value)
                || "0:0:0:0:0:0:0:1".equals(value)
                || "localhost".equals(value)
                || value.startsWith("127.");
    }

    private static String bearerToken(String header) {
        if (header == null) return null;
        String trimmed = header.trim();
        if (trimmed.length() < 8) return null;
        if (!trimmed.regionMatches(true, 0, "Bearer ", 0, 7)) return null;
        String token = trimmed.substring(7).trim();
        return token.isEmpty() ? null : token;
    }

    private static boolean constantTimeEquals(String provided, String expected) {
        if (expected == null || expected.isEmpty()) return false;
        byte[] left = provided.getBytes(StandardCharsets.UTF_8);
        byte[] right = expected.getBytes(StandardCharsets.UTF_8);
        return MessageDigest.isEqual(left, right);
    }
}
