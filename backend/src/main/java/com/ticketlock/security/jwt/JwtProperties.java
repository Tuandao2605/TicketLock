package com.ticketlock.security.jwt;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.core.io.Resource;

/**
 * Thuộc tính cấu hình JWT dùng cho Resource Server và phát hành access/refresh token khi bật profile {@code jwt}.
 *
 * @param issuer định danh bên phát hành token ({@code iss} claim)
 * @param audience định danh bên tiếp nhận token ({@code aud} claim)
 * @param accessTtl thời hạn sống của access token (tối đa 1 giờ)
 * @param refreshTtl thời hạn sống của refresh token (tối đa 30 ngày)
 * @param privateKey khóa riêng RSA PKCS#8 để ký access token
 * @param publicKey khóa công khai RSA X.509 để xác minh access token
 */
@ConfigurationProperties(prefix = "ticketlock.jwt")
public record JwtProperties(
        String issuer,
        String audience,
        Duration accessTtl,
        Duration refreshTtl,
        Resource privateKey,
        Resource publicKey) {
}
