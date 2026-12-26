package live.tomato;

import java.time.Instant;
import java.util.*;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.geo.*;
import org.springframework.data.redis.connection.RedisGeoCommands.GeoSearchCommandArgs;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.domain.geo.GeoReference;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.*;

@Service
public class DispatchService {
    private static final String QUEUE = "dispatch:queue";
    private static final String GEO = "riders:geo";
    private static final String SEEN = "riders:seen";
    private static final double RADIUS_KM = 5;
    private static final long OFFLINE_AFTER_SECONDS = 60;

    @Configuration
    @EnableScheduling
    static class Scheduling {}

    private final JdbcClient db;
    private final StringRedisTemplate redis;
    private final TransactionTemplate tx;

    DispatchService(JdbcClient db, StringRedisTemplate redis, TransactionTemplate tx) {
        this.db = db;
        this.redis = redis;
        this.tx = tx;
    }

    // ---- locations: Redis only, no database write per ping ----

    void ping(UUID rider, double lat, double lng) {
        redis.opsForZSet().add(SEEN, rider.toString(), Instant.now().getEpochSecond());
        redis.opsForGeo().add(GEO, new Point(lng, lat), rider.toString());
    }

    @Scheduled(fixedDelay = 10_000)
    void removeOfflineRiders() {
        long cutoff = Instant.now().getEpochSecond() - OFFLINE_AFTER_SECONDS;
        var silent = redis.opsForZSet().rangeByScore(SEEN, 0, cutoff);
        if (silent == null || silent.isEmpty()) return;
        Object[] ids = silent.toArray();
        redis.opsForZSet().remove(GEO, ids);
        redis.opsForZSet().remove(SEEN, ids);
    }

    // ---- queue ----

    void enqueueAfterCommit(UUID order) {
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override public void afterCommit() { enqueue(order); }
        });
    }

    private void enqueue(UUID order) { redis.opsForList().leftPush(QUEUE, order.toString()); }

    @Scheduled(fixedDelay = 200)
    void work() {
        for (int i = 0; i < 100; i++) {
            String id = redis.opsForList().rightPop(QUEUE);
            if (id == null) return;
            tryOffer(UUID.fromString(id));
        }
    }

    /** Safety net: the database is the truth, so a lost queue message is picked up again. */
    @Scheduled(fixedDelay = 3_000)
    void requeueWaiting() {
        Long queued = redis.opsForList().size(QUEUE);
        if (queued != null && queued > 0) return;
        db.sql("""
                SELECT o.id FROM orders o WHERE o.status = 'READY' AND o.rider_id IS NULL
                AND NOT EXISTS (SELECT 1 FROM offers f WHERE f.order_id = o.id AND f.status = 'PENDING')
                ORDER BY o.created_at LIMIT 100""")
            .query(UUID.class).list().forEach(this::enqueue);
    }

    // ---- offering ----

    private void tryOffer(UUID orderId) {
        tx.executeWithoutResult(s -> {
            // Row lock: two workers can never offer the same order together.
            var at = db.sql("""
                    SELECT u.lat, u.lng FROM orders o JOIN users u ON u.id = o.restaurant_id
                    WHERE o.id = ? AND o.status = 'READY' AND o.rider_id IS NULL
                    FOR UPDATE OF o""")
                .param(orderId).query().listOfRows();
            if (at.isEmpty()) return;
            boolean waiting = db.sql("SELECT count(*) FROM offers WHERE order_id = ? AND status = 'PENDING'")
                .param(orderId).query(Long.class).single() > 0;
            if (waiting) return;

            for (UUID rider : nearest((double) at.get(0).get("lat"), (double) at.get(0).get("lng"))) {
                // Riders who let an offer for this order expire are skipped for 2 minutes.
                boolean tried = db.sql("""
                        SELECT count(*) FROM offers WHERE order_id = ? AND rider_id = ?
                        AND expires_at > clock_timestamp() - interval '2 minutes'""")
                    .params(orderId, rider).query(Long.class).single() > 0;
                if (tried) continue;
                // Atomic capacity check: succeeds only while the rider has a free slot.
                int reserved = db.sql("UPDATE users SET load = load + 1 WHERE id = ? AND role = 'RIDER' AND load < capacity")
                    .param(rider).update();
                if (reserved == 0) continue;
                db.sql("""
                        INSERT INTO offers(id, order_id, rider_id, status, expires_at)
                        VALUES (?,?,?,'PENDING', clock_timestamp() + interval '30 seconds')""")
                    .params(UUID.randomUUID(), orderId, rider).update();
                return;
            }
        });
    }

    private List<UUID> nearest(double lat, double lng) {
        var results = redis.opsForGeo().search(GEO, GeoReference.fromCoordinate(lng, lat),
            new Distance(RADIUS_KM, Metrics.KILOMETERS),
            GeoSearchCommandArgs.newGeoSearchArgs().sortAscending().limit(100));
        if (results == null) return List.of();
        long cutoff = Instant.now().getEpochSecond() - OFFLINE_AFTER_SECONDS;
        return results.getContent().stream()
            .map(r -> r.getContent().getName())
            .filter(id -> {
                Double seen = redis.opsForZSet().score(SEEN, id);
                return seen != null && seen > cutoff;
            })
            .map(UUID::fromString).toList();
    }

    // ---- accept, expire, release ----

    void accept(UUID rider, UUID offerId) {
        tx.executeWithoutResult(s -> {
            UUID orderId = db.sql("SELECT order_id FROM offers WHERE id = ? AND rider_id = ?")
                .params(offerId, rider).query(UUID.class).optional()
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "NOT_FOUND", "Offer not found"));
            lock(orderId);
            String state = db.sql("SELECT status FROM offers WHERE id = ?").param(offerId).query(String.class).single();
            if (state.equals("ACCEPTED")) return; // repeated accept is harmless
            // A late accept fails here even if the expiry job has not run yet.
            int ok = db.sql("""
                    UPDATE offers SET status = 'ACCEPTED'
                    WHERE id = ? AND status = 'PENDING' AND expires_at > clock_timestamp()""")
                .param(offerId).update();
            if (ok == 0) throw new ApiException(HttpStatus.CONFLICT, "OFFER_EXPIRED", "Offer is no longer open");
            int assigned = db.sql("UPDATE orders SET rider_id = ? WHERE id = ? AND status = 'READY' AND rider_id IS NULL")
                .params(rider, orderId).update();
            if (assigned == 0) throw new ApiException(HttpStatus.CONFLICT, "ORDER_UNAVAILABLE", "Order is not available");
        });
    }

    @Scheduled(fixedDelay = 1_000)
    void expireOffers() {
        var due = db.sql("SELECT id, order_id FROM offers WHERE status = 'PENDING' AND expires_at <= clock_timestamp() LIMIT 200")
            .query().listOfRows();
        for (var offer : due) {
            UUID orderId = (UUID) offer.get("order_id");
            tx.executeWithoutResult(s -> {
                lock(orderId);
                db.sql("""
                        WITH gone AS (UPDATE offers SET status = 'EXPIRED'
                                      WHERE id = ? AND status = 'PENDING' RETURNING rider_id)
                        UPDATE users SET load = load - 1 WHERE id IN (SELECT rider_id FROM gone)""")
                    .param(offer.get("id")).update();
            });
            enqueue(orderId);
        }
    }

    /** Frees the rider's slot when an order is delivered or cancelled. Runs in the caller's transaction. */
    void release(UUID orderId) {
        db.sql("""
                WITH gone AS (UPDATE offers SET status = 'CLOSED'
                              WHERE order_id = ? AND status IN ('PENDING','ACCEPTED') RETURNING rider_id)
                UPDATE users SET load = load - 1 WHERE id IN (SELECT rider_id FROM gone)""")
            .param(orderId).update();
    }

    private void lock(UUID orderId) {
        db.sql("SELECT id FROM orders WHERE id = ? FOR UPDATE").param(orderId).query(UUID.class).single();
    }
}
