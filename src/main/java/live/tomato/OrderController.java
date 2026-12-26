package live.tomato;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;
import org.springframework.http.*;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/orders")
public class OrderController {
    record Item(@NotBlank String name, @Min(1) @Max(100) int qty, @Min(1) @Max(1_000_000) long price) {}
    record Drop(@NotNull @DecimalMin("-90") @DecimalMax("90") Double lat,
                @NotNull @DecimalMin("-180") @DecimalMax("180") Double lng) {}
    record Create(@NotNull UUID restaurantId, @NotEmpty @Size(max = 50) List<@NotNull @Valid Item> items,
                  @NotNull @Valid Drop drop) {}
    record StatusChange(@NotNull OrderStatus status) {}
    record OrderView(UUID id, OrderStatus status, long total, boolean paid,
                     UUID customerId, UUID restaurantId, UUID riderId) {}

    private final JdbcClient db;
    private final ObjectMapper json;
    private final DispatchService dispatch;
    OrderController(JdbcClient db, ObjectMapper json, DispatchService dispatch) {
        this.db = db;
        this.json = json;
        this.dispatch = dispatch;
    }

    @PostMapping
    @PreAuthorize("hasRole('CUSTOMER')")
    ResponseEntity<OrderView> create(@AuthenticationPrincipal Jwt user,
                                     @RequestHeader("Idempotency-Key") String key,
                                     @Valid @RequestBody Create req)
            throws JsonProcessingException, NoSuchAlgorithmException {
        if (key.isBlank() || key.length() > 200)
            throw new ApiException(HttpStatus.BAD_REQUEST, "BAD_KEY", "Invalid Idempotency-Key");
        boolean restaurant = db.sql("SELECT count(*) FROM users WHERE id = ? AND role = 'RESTAURANT'")
            .param(req.restaurantId()).query(Long.class).single() == 1;
        if (!restaurant) throw new ApiException(HttpStatus.BAD_REQUEST, "BAD_RESTAURANT", "Unknown restaurant");

        UUID customer = UUID.fromString(user.getSubject());
        String hash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
            .digest(json.writeValueAsString(req).getBytes(StandardCharsets.UTF_8)));
        long total = req.items().stream().mapToLong(i -> i.qty() * i.price()).sum();

        // The unique constraint makes parallel retries safe: only one insert wins.
        int inserted = db.sql("""
                INSERT INTO orders(id, customer_id, restaurant_id, status, total, items,
                                   drop_lat, drop_lng, idem_key, request_hash)
                VALUES (?,?,?,'PLACED',?,?,?,?,?,?)
                ON CONFLICT (customer_id, idem_key) DO NOTHING""")
            .params(UUID.randomUUID(), customer, req.restaurantId(), total,
                    json.writeValueAsString(req.items()), req.drop().lat(), req.drop().lng(), key, hash)
            .update();

        var existing = db.sql("SELECT id, request_hash FROM orders WHERE customer_id = ? AND idem_key = ?")
            .params(customer, key).query().singleRow();
        if (!hash.equals(existing.get("request_hash")))
            throw new ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "KEY_REUSED", "Key used with another body");
        return ResponseEntity.status(inserted == 1 ? 201 : 200).body(find((UUID) existing.get("id")));
    }

    @GetMapping("/{id}")
    OrderView get(@AuthenticationPrincipal Jwt user, @PathVariable UUID id) {
        return visible(user, id);
    }

    @PostMapping("/{id}/status")
    @Transactional
    public OrderView change(@AuthenticationPrincipal Jwt user, @PathVariable UUID id,
                            @Valid @RequestBody StatusChange req) {
        OrderView order = visible(user, id);
        OrderStatus next = req.status();
        if (!order.status().allows(next, user.getClaimAsString("role")))
            throw new ApiException(HttpStatus.CONFLICT, "ILLEGAL_TRANSITION",
                order.status() + " cannot move to " + next);
        if (next == OrderStatus.ACCEPTED && !order.paid())
            throw new ApiException(HttpStatus.CONFLICT, "PAYMENT_PENDING", "Order is not paid");
        // Compare-and-set: fails if someone else changed the status first.
        int updated = db.sql("UPDATE orders SET status = ? WHERE id = ? AND status = ?")
            .params(next.name(), id, order.status().name()).update();
        if (updated == 0) throw new ApiException(HttpStatus.CONFLICT, "STALE_STATE", "Order changed, retry");
        if (next == OrderStatus.DELIVERED || next == OrderStatus.CANCELLED) dispatch.release(id);
        if (next == OrderStatus.READY) dispatch.enqueueAfterCommit(id);
        return find(id);
    }

    private OrderView visible(Jwt user, UUID id) {
        OrderView o = find(id);
        UUID me = UUID.fromString(user.getSubject());
        boolean allowed = "ADMIN".equals(user.getClaimAsString("role"))
            || me.equals(o.customerId()) || me.equals(o.restaurantId()) || me.equals(o.riderId());
        if (!allowed) throw new ApiException(HttpStatus.NOT_FOUND, "NOT_FOUND", "Order not found");
        return o;
    }

    private OrderView find(UUID id) {
        return db.sql("SELECT id, status, total, paid, customer_id, restaurant_id, rider_id FROM orders WHERE id = ?")
            .param(id).query(OrderView.class).optional()
            .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "NOT_FOUND", "Order not found"));
    }
}
