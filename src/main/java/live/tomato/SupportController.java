package live.tomato;

import com.fasterxml.jackson.annotation.JsonAlias;
import com.fasterxml.jackson.databind.JsonNode;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import java.time.Duration;
import java.util.*;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.client.RestClient;

@RestController
public class SupportController {
    record Question(@NotBlank @Size(max = 500) String question,
                    @JsonAlias("order_id") UUID orderId) {}

    private static final Map<String, String> TOOLS = Map.of(
        "get_order_status", "Current status, payment state and whether a rider is assigned",
        "get_order_timeline", "When each status was reached, in minutes ago",
        "get_delay_reason", "Classified reason why the order is late, if it is");

    private static final Map<String, String> REASONS = Map.of(
        "ON_TIME", "It is within the expected time.",
        "PAYMENT_PENDING", "We have not received the payment confirmation yet.",
        "RESTAURANT_NOT_ACCEPTING", "The restaurant has not accepted it yet.",
        "KITCHEN_DELAY", "The restaurant is taking longer than usual to prepare it.",
        "NO_RIDER_AVAILABLE", "We are still looking for a free rider nearby.",
        "PICKUP_DELAY", "The rider has not picked it up yet.",
        "DELIVERY_DELAY", "The trip to your address is taking longer than usual.",
        "CANCELLED", "The order was cancelled.",
        "DELIVERED", "It has already been delivered.");

    private final JdbcClient db;
    private final RestClient llm;
    private final String apiKey;
    private final String model;

    SupportController(JdbcClient db, @Value("${llm.base-url}") String baseUrl,
                      @Value("${llm.api-key}") String apiKey, @Value("${llm.model}") String model) {
        this.db = db;
        this.apiKey = apiKey;
        this.model = model;
        var factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(Duration.ofSeconds(5));
        factory.setReadTimeout(Duration.ofSeconds(15));
        this.llm = RestClient.builder().baseUrl(baseUrl).requestFactory(factory).build();
    }

    @PostMapping("/api/support/ask")
    @PreAuthorize("hasAnyRole('CUSTOMER','ADMIN')")
    Map<String, Object> ask(@AuthenticationPrincipal Jwt user, @Valid @RequestBody Question q) {
        UUID orderId = resolve(user, q.orderId());
        var used = new ArrayList<String>();
        String answer = null;
        if (!apiKey.isBlank()) {
            try {
                answer = askModel(q.question(), orderId, used);
            } catch (RuntimeException e) {
                LoggerFactory.getLogger(SupportController.class).warn("LLM failed: {}", e.toString());
            }
        }
        var facts = facts(orderId);
        String source = "llm";
        if (answer == null || used.isEmpty() || contradicts(answer, orderId)) {
            source = "template";
            answer = "Your order status is " + facts.status() + ". " + REASONS.get(facts.reason());
        }
        return Map.of("answer", answer, "order_id", orderId, "status", facts.status(),
            "delay_reason", facts.reason(), "source", source, "tool_calls", used);
    }

    @GetMapping("/api/ops/delays")
    @PreAuthorize("hasRole('ADMIN')")
    List<Map<String, Object>> delays() {
        var out = new ArrayList<Map<String, Object>>();
        for (UUID id : db.sql("SELECT id FROM orders WHERE status NOT IN ('DELIVERED','CANCELLED') ORDER BY created_at LIMIT 200")
                .query(UUID.class).list()) {
            var f = facts(id);
            if (!f.reason().equals("ON_TIME")) out.add(Map.of("order_id", id, "status", f.status(), "reason", f.reason()));
        }
        return out;
    }

    /** The order comes from the logged-in user, never from the model's output. */
    private UUID resolve(Jwt user, UUID requested) {
        UUID me = UUID.fromString(user.getSubject());
        boolean admin = "ADMIN".equals(user.getClaimAsString("role"));
        var query = requested != null
            ? db.sql("SELECT id FROM orders WHERE id = ? AND (? OR customer_id = ?)").params(requested, admin, me)
            : db.sql("SELECT id FROM orders WHERE customer_id = ? ORDER BY created_at DESC LIMIT 1").param(me);
        return query.query(UUID.class).optional()
            .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "NOT_FOUND", "Order not found"));
    }

    // ---- facts from the database ----

    record Facts(String status, boolean paid, boolean riderAssigned, long minutesInStatus,
                 long minutesTotal, String reason) {}

    private Facts facts(UUID id) {
        var row = db.sql("""
                SELECT o.status, o.paid, o.rider_id IS NOT NULL AS has_rider,
                  EXTRACT(EPOCH FROM now() - o.created_at) / 60 AS total,
                  EXTRACT(EPOCH FROM now() - COALESCE(
                    (SELECT max(at) FROM order_events e WHERE e.order_id = o.id), o.created_at)) / 60 AS stage
                FROM orders o WHERE o.id = ?""")
            .param(id).query().singleRow();
        String status = (String) row.get("status");
        boolean paid = (boolean) row.get("paid");
        boolean rider = (boolean) row.get("has_rider");
        long stage = ((Number) row.get("stage")).longValue();
        long total = ((Number) row.get("total")).longValue();
        String reason = switch (status) {
            case "PLACED" -> stage < 5 ? "ON_TIME" : paid ? "RESTAURANT_NOT_ACCEPTING" : "PAYMENT_PENDING";
            case "ACCEPTED" -> stage < 20 ? "ON_TIME" : "KITCHEN_DELAY";
            case "READY" -> !rider && stage >= 3 ? "NO_RIDER_AVAILABLE" : stage >= 10 ? "PICKUP_DELAY" : "ON_TIME";
            case "PICKED_UP" -> stage < 30 ? "ON_TIME" : "DELIVERY_DELAY";
            case "CANCELLED" -> "CANCELLED";
            case "DELIVERED" -> "DELIVERED";
            default -> "ON_TIME";
        };
        return new Facts(status, paid, rider, stage, total, reason);
    }

    private Object runTool(String name, UUID id) {
        return switch (name) {
            case "get_order_status" -> facts(id);
            case "get_order_timeline" -> db.sql("""
                    SELECT status, floor(EXTRACT(EPOCH FROM now() - at) / 60) AS minutes_ago
                    FROM order_events WHERE order_id = ? ORDER BY seq""").param(id).query().listOfRows();
            case "get_delay_reason" -> {
                var f = facts(id);
                yield Map.of("reason", f.reason(), "explanation", REASONS.get(f.reason()));
            }
            default -> Map.of("error", "unknown tool");
        };
    }

    /** Rejects answers that claim a step the order never reached. */
    private boolean contradicts(String answer, UUID id) {
        var reached = db.sql("SELECT status FROM order_events WHERE order_id = ?").param(id).query(String.class).list();
        String text = answer.toLowerCase(Locale.ROOT);
        return (text.contains("delivered") && !reached.contains("DELIVERED"))
            || (text.contains("picked up") && !reached.contains("PICKED_UP"))
            || (text.contains("cancel") && !reached.contains("CANCELLED"));
    }

    // ---- model with tool calls ----

    private String askModel(String question, UUID orderId, List<String> used) {
        var messages = new ArrayList<Object>();
        messages.add(Map.of("role", "system", "content", """
            You are a food delivery support agent. Always call the tools before answering.
            Use only facts from tool results. Never guess a status, time or reason.
            Answer in at most three sentences. Refuse questions unrelated to this order."""));
        messages.add(Map.of("role", "user", "content", question));
        var tools = TOOLS.entrySet().stream().map(t -> Map.of("type", "function", "function", Map.of(
            "name", t.getKey(), "description", t.getValue(),
            "parameters", Map.of("type", "object", "properties", Map.of())))).toList();

        for (int turn = 0; turn < 4; turn++) {
            JsonNode res = llm.post().uri("/chat/completions")
                .header("Authorization", "Bearer " + apiKey)
                .contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("model", model, "messages", messages, "tools", tools,
                             "tool_choice", turn == 0 ? "required" : "auto", "temperature", 0))
                .retrieve().body(JsonNode.class);
            JsonNode message = res.path("choices").path(0).path("message");
            JsonNode calls = message.path("tool_calls");
            if (calls.isEmpty()) {
                String content = message.path("content").asText("").trim();
                return content.isEmpty() ? null : content;
            }
            messages.add(Map.of("role", "assistant", "tool_calls", calls));
            for (JsonNode call : calls) {
                String name = call.path("function").path("name").asText();
                used.add(name);
                messages.add(Map.of("role", "tool", "tool_call_id", call.path("id").asText(),
                                    "content", String.valueOf(runTool(name, orderId))));
            }
        }
        return null;
    }
}
