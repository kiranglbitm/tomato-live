package live.tomato;

import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import java.util.*;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/riders/{id}")
@PreAuthorize("hasRole('RIDER')")
public class RiderController {
    record Location(@NotNull @DecimalMin("-85") @DecimalMax("85") Double lat,
                    @NotNull @DecimalMin("-180") @DecimalMax("180") Double lng) {}

    private final DispatchService dispatch;
    private final JdbcClient db;
    RiderController(DispatchService dispatch, JdbcClient db) { this.dispatch = dispatch; this.db = db; }

    @PostMapping("/location")
    Map<String, Object> location(@AuthenticationPrincipal Jwt user, @PathVariable UUID id,
                                 @Valid @RequestBody Location at) {
        self(user, id);
        dispatch.ping(id, at.lat(), at.lng());
        return Map.of("ok", true);
    }

    @GetMapping("/offers")
    Map<String, Object> offers(@AuthenticationPrincipal Jwt user, @PathVariable UUID id) {
        self(user, id);
        var rows = db.sql("""
                SELECT id AS offer_id, order_id FROM offers
                WHERE rider_id = ? AND status = 'PENDING' AND expires_at > clock_timestamp()""")
            .param(id).query().listOfRows();
        return Map.of("offers", rows);
    }

    @PostMapping("/offers/{offerId}/accept")
    Map<String, Object> accept(@AuthenticationPrincipal Jwt user, @PathVariable UUID id,
                               @PathVariable UUID offerId) {
        self(user, id);
        dispatch.accept(id, offerId);
        return Map.of("accepted", true);
    }

    private void self(Jwt user, UUID id) {
        if (!id.toString().equals(user.getSubject()))
            throw new ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN", "Not your rider account");
    }
}
