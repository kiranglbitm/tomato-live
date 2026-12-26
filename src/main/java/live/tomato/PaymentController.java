package live.tomato;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.*;
import java.util.regex.Pattern;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

@RestController
public class PaymentController {
    private static final Pattern SIGNATURE = Pattern.compile("t=(\\d{1,12}),v1=([0-9a-f]{64})");
    private static final long TOLERANCE_SECONDS = 300;

    private final JdbcClient db;
    private final ObjectMapper json;
    private final byte[] secret;

    PaymentController(JdbcClient db, ObjectMapper json, @Value("${webhook.secret}") String secret) {
        this.db = db;
        this.json = json;
        this.secret = secret.getBytes(StandardCharsets.UTF_8);
    }

    @PostMapping("/api/payments/webhook")
    @Transactional
    public Map<String, Object> webhook(@RequestHeader("X-Signature") String header, @RequestBody byte[] body)
            throws GeneralSecurityException, IOException {
        verify(header, body);

        JsonNode event = json.readTree(body);
        String eventId = event.path("id").asText("");
        JsonNode data = event.path("data");
        if (eventId.isBlank() || !"payment.succeeded".equals(event.path("type").asText())
                || !data.path("amount").isIntegralNumber())
            throw bad("BAD_EVENT", "Invalid event");
        UUID orderId;
        try {
            orderId = UUID.fromString(data.path("order_id").asText(""));
        } catch (IllegalArgumentException e) {
            throw bad("BAD_EVENT", "Invalid order_id");
        }

        // Lock the order so two deliveries cannot process it at the same time.
        var order = db.sql("SELECT total, status FROM orders WHERE id = ? FOR UPDATE")
            .param(orderId).query().listOfRows().stream().findFirst()
            .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "NOT_FOUND", "Order not found"));

        int fresh = db.sql("INSERT INTO payment_events(id, order_id) VALUES (?,?) ON CONFLICT DO NOTHING")
            .params(eventId, orderId).update();
        if (fresh == 0) return Map.of("received", true, "duplicate", true);

        // Throwing rolls back the event insert too.
        if (((Number) order.get("total")).longValue() != data.path("amount").asLong())
            throw bad("AMOUNT_MISMATCH", "Amount does not match order total");
        if ("CANCELLED".equals(order.get("status")))
            throw new ApiException(HttpStatus.CONFLICT, "ORDER_CANCELLED", "Order is cancelled");

        db.sql("UPDATE orders SET paid = TRUE WHERE id = ?").param(orderId).update();
        return Map.of("received", true, "duplicate", false);
    }

    private void verify(String header, byte[] body) throws GeneralSecurityException {
        var match = SIGNATURE.matcher(header);
        if (!match.matches()) throw unauthorized();
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secret, "HmacSHA256"));
        mac.update((match.group(1) + ".").getBytes(StandardCharsets.UTF_8));
        byte[] expected = mac.doFinal(body);
        // Constant-time comparison.
        if (!MessageDigest.isEqual(expected, HexFormat.of().parseHex(match.group(2)))) throw unauthorized();
        if (Math.abs(Instant.now().getEpochSecond() - Long.parseLong(match.group(1))) > TOLERANCE_SECONDS)
            throw unauthorized();
    }

    private static ApiException unauthorized() {
        return new ApiException(HttpStatus.UNAUTHORIZED, "BAD_SIGNATURE", "Signature rejected");
    }

    private static ApiException bad(String code, String message) {
        return new ApiException(HttpStatus.BAD_REQUEST, code, message);
    }
}
