package live.tomato;

import com.fasterxml.jackson.annotation.JsonProperty;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.stream.IntStream;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.*;
import org.springframework.web.bind.annotation.*;

@RestController
@ConditionalOnProperty(name = "eval.enabled", havingValue = "true")
public class EvalController {
    record Point(@NotNull @DecimalMin("-90") @DecimalMax("90") Double lat,
                 @NotNull @DecimalMin("-180") @DecimalMax("180") Double lng) {}
    record Request(@Min(0) @Max(500) int riders, @Min(0) @Max(500) int restaurants,
                   @Min(0) @Max(500) int customers, @NotNull @Valid Point near,
                   @JsonProperty("rider_capacity") @Min(1) @Max(10) int riderCapacity) {}

    private final JdbcClient db;
    private final JwtEncoder jwt;
    EvalController(JdbcClient db, JwtEncoder jwt) { this.db = db; this.jwt = jwt; }

    @PostMapping("/api/eval/actors")
    Map<String, Object> actors(@Valid @RequestBody Request r) {
        return Map.of(
            "riders", create(r.riders(), "RIDER", r.riderCapacity(), r.near()),
            "restaurants", create(r.restaurants(), "RESTAURANT", 0, r.near()),
            "customers", create(r.customers(), "CUSTOMER", 0, r.near()));
    }

    private List<Map<String, Object>> create(int n, String role, int capacity, Point p) {
        return IntStream.range(0, n).mapToObj(i -> {
            UUID id = UUID.randomUUID();
            db.sql("INSERT INTO users(id, role, capacity, lat, lng) VALUES (?,?,?,?,?)")
              .params(id, role, capacity, p.lat(), p.lng()).update();
            var claims = JwtClaimsSet.builder().subject(id.toString()).claim("role", role)
                .expiresAt(Instant.now().plus(7, ChronoUnit.DAYS)).build();
            String token = jwt.encode(JwtEncoderParameters.from(
                JwsHeader.with(MacAlgorithm.HS256).build(), claims)).getTokenValue();
            Map<String, Object> actor = new LinkedHashMap<>();
            actor.put("id", id);
            actor.put("token", token);
            if (role.equals("RIDER")) actor.put("capacity", capacity);
            return actor;
        }).toList();
    }
}
