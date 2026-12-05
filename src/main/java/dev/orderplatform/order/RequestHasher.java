package dev.orderplatform.order;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.stream.Collectors;

/**
 * Fingerprints an order request so a reused Idempotency-Key with a <em>different</em> body can be rejected.
 * Lines are sorted first, so the same items in a different order count as the same request.
 */
final class RequestHasher {

    private RequestHasher() {
    }

    static String hash(PlaceOrderRequest request) {
        String canonical = request.items().stream()
                .sorted(Comparator.comparing(OrderLine::productId))
                .map(line -> line.productId() + "x" + line.quantity())
                .collect(Collectors.joining(","));
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(canonical.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is required by every JVM", e);
        }
    }
}
