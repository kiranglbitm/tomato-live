package live.tomato;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.*;
import org.springframework.web.bind.annotation.*;

@RestController
public class AdminAuthController {
    record Login(@NotBlank String password) {}

    private final JwtEncoder jwt;
    private final String password;
    AdminAuthController(JwtEncoder jwt, @Value("${admin.password}") String password) {
        this.jwt = jwt;
        this.password = password;
    }

    @PostMapping("/api/auth/admin-login")
    Map<String, Object> login(@Valid @RequestBody Login req) {
        if (password.isBlank() || !MessageDigest.isEqual(
                password.getBytes(StandardCharsets.UTF_8), req.password().getBytes(StandardCharsets.UTF_8)))
            throw new ApiException(HttpStatus.UNAUTHORIZED, "UNAUTHORIZED", "Wrong password");
        var claims = JwtClaimsSet.builder().subject(UUID.randomUUID().toString()).claim("role", "ADMIN")
            .expiresAt(Instant.now().plusSeconds(8 * 3600)).build();
        return Map.of("token", jwt.encode(JwtEncoderParameters.from(
            JwsHeader.with(MacAlgorithm.HS256).build(), claims)).getTokenValue());
    }
}
