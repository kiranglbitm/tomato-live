package live.tomato;

import java.io.IOException;
import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.*;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

@RestController
public class TrackingController {
    private static final double METRES_PER_SECOND = 20_000.0 / 3600; // assumed city speed
    private static final double ROAD_FACTOR = 1.3;                   // roads are longer than a straight line
    private static final long PREP_SECONDS = 15 * 60;                // assumed kitchen time

    private static final class Subscriber {
        final UUID orderId;
        final SseEmitter emitter = new SseEmitter(30 * 60 * 1000L);
        long lastSeq;
        String lastUpdate;
        long lastSentAt = System.currentTimeMillis();
        Subscriber(UUID orderId) { this.orderId = orderId; }
    }

    private final List<Subscriber> subscribers = new CopyOnWriteArrayList<>();
    private final JdbcClient db;
    private final StringRedisTemplate redis;

    TrackingController(JdbcClient db, StringRedisTemplate redis) {
        this.db = db;
        this.redis = redis;
    }

    @GetMapping(value = "/api/orders/{id}/track", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    SseEmitter track(@AuthenticationPrincipal Jwt user, @PathVariable UUID id) {
        UUID me = UUID.fromString(user.getSubject());
        boolean admin = "ADMIN".equals(user.getClaimAsString("role"));
        long visible = db.sql("""
                SELECT count(*) FROM orders WHERE id = ?
                AND (? OR customer_id = ? OR restaurant_id = ? OR rider_id = ?)""")
            .params(id, admin, me, me, me).query(Long.class).single();
        if (visible == 0) throw new ApiException(HttpStatus.NOT_FOUND, "NOT_FOUND", "Order not found");

        var sub = new Subscriber(id);
        sub.emitter.onCompletion(() -> subscribers.remove(sub));
        sub.emitter.onTimeout(() -> subscribers.remove(sub));
        sub.emitter.onError(e -> subscribers.remove(sub));
        subscribers.add(sub);
        return sub.emitter;
    }

    @Scheduled(fixedDelay = 1000)
    void push() {
        for (var sub : subscribers) {
            try {
                send(sub);
            } catch (IOException | RuntimeException e) { // client went away
                subscribers.remove(sub);
                sub.emitter.completeWithError(e);
            }
        }
    }

    private void send(Subscriber sub) throws IOException {
        for (var e : db.sql("SELECT seq, status FROM order_events WHERE order_id = ? AND seq > ? ORDER BY seq")
                .params(sub.orderId, sub.lastSeq).query().listOfRows()) {
            sub.emitter.send(SseEmitter.event().name("status")
                .data(Map.of("orderId", sub.orderId, "status", e.get("status")), MediaType.APPLICATION_JSON));
            sub.lastSeq = ((Number) e.get("seq")).longValue();
            sub.lastSentAt = System.currentTimeMillis();
        }

        var o = db.sql("""
                SELECT o.status, o.rider_id, o.drop_lat, o.drop_lng, r.lat, r.lng,
                       EXTRACT(EPOCH FROM now() - o.created_at) AS age
                FROM orders o JOIN users r ON r.id = o.restaurant_id WHERE o.id = ?""")
            .param(sub.orderId).query().singleRow();
        String status = (String) o.get("status");
        double[] rider = location((UUID) o.get("rider_id"));
        Long eta = eta(status, rider,
            new double[] {(double) o.get("lat"), (double) o.get("lng")},
            new double[] {(double) o.get("drop_lat"), (double) o.get("drop_lng")},
            ((Number) o.get("age")).longValue());

        var update = new LinkedHashMap<String, Object>();
        update.put("status", status);
        update.put("rider", rider == null ? null : Map.of("lat", rider[0], "lng", rider[1]));
        update.put("etaSeconds", eta);
        if (!update.toString().equals(sub.lastUpdate)) {
            sub.emitter.send(SseEmitter.event().name("update").data(update, MediaType.APPLICATION_JSON));
            sub.lastUpdate = update.toString();
            sub.lastSentAt = System.currentTimeMillis();
        } else if (System.currentTimeMillis() - sub.lastSentAt > 15_000) {
            sub.emitter.send(SseEmitter.event().comment("keep-alive"));
            sub.lastSentAt = System.currentTimeMillis();
        }

        if (status.equals("DELIVERED") || status.equals("CANCELLED")) {
            subscribers.remove(sub);
            sub.emitter.complete();
        }
    }

    /** Null when there is no rider or the rider has been silent for 60 seconds. */
    private double[] location(UUID rider) {
        if (rider == null) return null;
        Double seen = redis.opsForZSet().score("riders:seen", rider.toString());
        if (seen == null || seen < System.currentTimeMillis() / 1000.0 - 60) return null;
        var points = redis.opsForGeo().position("riders:geo", rider.toString());
        if (points == null || points.isEmpty() || points.get(0) == null) return null;
        return new double[] {points.get(0).getY(), points.get(0).getX()};
    }

    private static Long eta(String status, double[] rider, double[] restaurant, double[] drop, long age) {
        if (status.equals("CANCELLED")) return null;
        if (status.equals("DELIVERED")) return 0L;
        double seconds;
        if (status.equals("PICKED_UP")) {
            seconds = travel(rider == null ? restaurant : rider, drop);
        } else {
            double prep = status.equals("READY") ? 0 : Math.max(0, PREP_SECONDS - age);
            double toRestaurant = rider == null ? 180 : travel(rider, restaurant);
            seconds = Math.max(prep, toRestaurant) + travel(restaurant, drop);
        }
        return (long) Math.ceil(seconds / 10) * 10;
    }

    /** Haversine distance turned into seconds. */
    private static double travel(double[] a, double[] b) {
        double dLat = Math.toRadians(b[0] - a[0]);
        double dLng = Math.toRadians(b[1] - a[1]);
        double h = Math.pow(Math.sin(dLat / 2), 2)
            + Math.cos(Math.toRadians(a[0])) * Math.cos(Math.toRadians(b[0])) * Math.pow(Math.sin(dLng / 2), 2);
        double metres = 2 * 6_371_000 * Math.asin(Math.sqrt(h));
        return metres * ROAD_FACTOR / METRES_PER_SECOND;
    }
}
