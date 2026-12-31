package com.flashbook.identity;

import com.nimbusds.jose.jwk.source.ImmutableSecret;
import com.flashbook.shared.RequestLog;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.oauth2.core.*;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.*;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.web.SecurityFilterChain;
import tools.jackson.databind.ObjectMapper;

import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import java.io.IOException;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.List;
import java.util.Map;

@Configuration
class SecurityConfig {
    static final String ISSUER = "flashbook";
    static final String AUDIENCE = "flashbook-api";

    @Bean
    PasswordEncoder passwords() { return new BCryptPasswordEncoder(); }

    // One process-local key for the demo. Restarting the service invalidates existing sessions.
    @Bean
    SecretKey signingKey() throws NoSuchAlgorithmException {
        var generator = KeyGenerator.getInstance("HmacSHA256");
        generator.init(256);
        return generator.generateKey();
    }

    @Bean
    JwtEncoder encoder(SecretKey key) {
        return new NimbusJwtEncoder(new ImmutableSecret<>(key));
    }

    @Bean
    JwtDecoder decoder(SecretKey key) {
        var decoder = NimbusJwtDecoder.withSecretKey(key).macAlgorithm(MacAlgorithm.HS256).build();
        OAuth2TokenValidator<Jwt> claims = jwt -> {
            if (jwt.getExpiresAt() != null && jwt.getAudience() != null && jwt.getAudience().contains(AUDIENCE)
                    && jwt.getSubject() != null && jwt.getSubject().matches("[1-9][0-9]{0,18}")) {
                return OAuth2TokenValidatorResult.success();
            }
            return OAuth2TokenValidatorResult.failure(new OAuth2Error("invalid_token"));
        };
        decoder.setJwtValidator(new DelegatingOAuth2TokenValidator<>(new JwtTimestampValidator(Duration.ZERO),
                new JwtIssuerValidator(ISSUER), claims));
        return decoder;
    }

    @Bean
    SecurityFilterChain api(HttpSecurity http, ObjectMapper mapper, JdbcClient db) throws Exception {
        var errors = new SecurityErrors(mapper);
        return http
                .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .requestCache(c -> c.disable())
                // API clients send bearer headers only. No browser cookie or form authentication.
                .csrf(c -> c.disable())
                .authorizeHttpRequests(auth -> auth
                        .requestMatchers(HttpMethod.GET, "/actuator/health", "/actuator/health/liveness",
                                "/actuator/health/readiness").permitAll()
                        .requestMatchers(HttpMethod.POST, "/api/v1/auth/login").permitAll()
                        .requestMatchers("/api/v1/admin/**").hasRole("ADMIN")
                        .requestMatchers("/api/v1/bookings", "/api/v1/bookings/**").hasRole("CUSTOMER")
                        .requestMatchers(HttpMethod.GET, "/api/v1/events", "/api/v1/events/**")
                            .hasAnyRole("ADMIN","CUSTOMER")
                        .anyRequest().denyAll())
                .exceptionHandling(e -> e
                        .authenticationEntryPoint((req,res,ex) -> errors.unauthorized(res))
                        .accessDeniedHandler((req,res,ex) -> errors.forbidden(res)))
                .oauth2ResourceServer(o -> o
                        .authenticationEntryPoint((req,res,ex) -> errors.unauthorized(res))
                        .accessDeniedHandler((req,res,ex) -> errors.forbidden(res))
                        .jwt(j -> j.jwtAuthenticationConverter(jwt -> {
                            // A role change or admin suspension takes effect before the token expires.
                            String role = db.sql("""
                                    SELECT role FROM users WHERE id=? AND role=?
                                    AND (role='CUSTOMER' OR blocked_at IS NULL)
                                    """).params(Long.parseLong(jwt.getSubject()),jwt.getClaimAsString("role"))
                                    .query(String.class).optional().orElseThrow(() ->
                                            new OAuth2AuthenticationException(new OAuth2Error("invalid_token")));
                            return new JwtAuthenticationToken(jwt,List.of(new SimpleGrantedAuthority("ROLE_"+role)));
                        })))
                .build();
    }

    private record SecurityErrors(ObjectMapper mapper) {
        void unauthorized(HttpServletResponse response) throws IOException {
            response.setHeader("WWW-Authenticate","Bearer");
            write(response,401,"AUTH_REQUIRED","A valid bearer token is required.");
        }
        void forbidden(HttpServletResponse response) throws IOException {
            write(response,403,"ROLE_FORBIDDEN","This role cannot perform the operation.");
        }
        void write(HttpServletResponse response, int status, String code, String detail) throws IOException {
            response.setStatus(status);
            response.setContentType("application/problem+json");
            mapper.writeValue(response.getOutputStream(), Map.of("type","urn:flashbook:problem:"+code,
                    "title",status==401 ? "Unauthorized" : "Forbidden","status",status,"code",code,
                    "detail",detail,"traceId",RequestLog.traceId()));
        }
    }
}
