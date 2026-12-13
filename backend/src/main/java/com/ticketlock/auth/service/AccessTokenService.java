package com.ticketlock.auth.service;

import com.ticketlock.auth.dto.LoginRequest;
import com.ticketlock.security.jwt.JwtProperties;
import com.ticketlock.user.api.UserAccounts;
import com.ticketlock.user.api.UserAccounts.Account;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import org.springframework.context.annotation.Profile;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.oauth2.jose.jws.SignatureAlgorithm;
import org.springframework.security.oauth2.jwt.*;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@Profile("jwt")
public class AccessTokenService {
    private final AuthenticationManager authenticationManager;
    private final UserAccounts users;
    private final JwtEncoder encoder;
    private final String issuer;
    private final String audience;
    private final Duration ttl;

    public AccessTokenService(AuthenticationManager authenticationManager, UserAccounts users,
            JwtEncoder encoder, JwtProperties properties) {
        Duration ttl = properties.accessTtl();
        if (ttl == null || ttl.isNegative() || ttl.isZero() || ttl.compareTo(Duration.ofHours(1)) > 0) {
            throw new IllegalArgumentException("Access token TTL phải lớn hơn 0 và không quá một giờ.");
        }
        this.authenticationManager = authenticationManager;
        this.users = users;
        this.encoder = encoder;
        this.issuer = Objects.requireNonNull(properties.issuer(), "Thiếu cấu hình ticketlock.jwt.issuer");
        this.audience = Objects.requireNonNull(properties.audience(), "Thiếu cấu hình ticketlock.jwt.audience");
        this.ttl = ttl;
    }

    @Transactional(readOnly = true)
    public Account authenticate(LoginRequest request) {
        if (request.password().getBytes(StandardCharsets.UTF_8).length > 72) {
            throw new BadCredentialsException("Thông tin đăng nhập không hợp lệ");
        }
        var authentication = authenticationManager.authenticate(
                UsernamePasswordAuthenticationToken.unauthenticated(request.email(), request.password()));
        var account = users.findById(UUID.fromString(authentication.getName())).filter(user -> user.enabled())
                .orElseThrow(() -> new BadCredentialsException("Thông tin đăng nhập không hợp lệ"));
        return account;
    }

    public String issueFor(Account account) {
        Instant now = Instant.now();
        var claims = JwtClaimsSet.builder().issuer(issuer).subject(account.id().toString())
                .audience(List.of(audience)).issuedAt(now).expiresAt(now.plus(ttl))
                .id(UUID.randomUUID().toString()).claim("roles", List.of(account.role())).build();
        var header = JwsHeader.with(SignatureAlgorithm.RS256).build();
        return encoder.encode(JwtEncoderParameters.from(header, claims)).getTokenValue();
    }

    public long accessTtlSeconds() { return ttl.toSeconds(); }
}
