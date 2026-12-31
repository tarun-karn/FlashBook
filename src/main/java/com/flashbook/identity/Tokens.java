package com.flashbook.identity;

import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.*;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;

@Service
public class Tokens {
    private final JwtEncoder encoder;

    public Tokens(JwtEncoder encoder) { this.encoder = encoder; }

    public record Session(String accessToken, String tokenType, Instant expiresAt, long userId, String role) {}

    public Session issue(long userId, String role) {
        var now = Instant.now().truncatedTo(ChronoUnit.SECONDS);
        var expiry = now.plus(15, ChronoUnit.MINUTES);
        var claims = JwtClaimsSet.builder().issuer(SecurityConfig.ISSUER)
                .subject(Long.toString(userId)).audience(List.of(SecurityConfig.AUDIENCE))
                .issuedAt(now).expiresAt(expiry).id(UUID.randomUUID().toString())
                .claim("role",role).build();
        var header = JwsHeader.with(MacAlgorithm.HS256).build();
        String jwt = encoder.encode(JwtEncoderParameters.from(header,claims)).getTokenValue();
        return new Session(jwt,"Bearer",expiry,userId,role);
    }
}
