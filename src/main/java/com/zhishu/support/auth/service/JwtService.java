package com.zhishu.support.auth.service;

import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.JOSEObjectType;
import com.nimbusds.jose.crypto.MACSigner;
import com.nimbusds.jose.crypto.MACVerifier;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import com.zhishu.support.auth.config.JwtProperties;
import com.zhishu.support.auth.exception.JwtException;
import com.zhishu.support.user.entity.AppUser;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.text.ParseException;
import java.time.Duration;
import java.time.Instant;
import java.util.Date;
import java.util.List;

@Component
@EnableConfigurationProperties(JwtProperties.class)
public class JwtService {

    private static final String ISSUER = "zhishu-support";
    private static final long DEFAULT_EXPIRATION_MINUTES = 120;
    private static final int MIN_SECRET_BYTES = 32;

    private final JwtProperties properties;

    public JwtService(JwtProperties properties) {
        this.properties = properties;
    }

    public String issueToken(AppUser user, List<String> roleCodes) {
        return issueToken(user, roleCodes, Instant.now().plus(Duration.ofMinutes(expirationMinutes())));
    }

    /**
     * 按指定过期时间签发，供测试构造过期令牌等场景使用。
     */
    public String issueToken(AppUser user, List<String> roleCodes, Instant expiresAt) {
        Instant now = Instant.now();
        try {
            JWTClaimsSet claims = new JWTClaimsSet.Builder()
                    .issuer(ISSUER)
                    .subject(user.getUsername())
                    .claim("uid", user.getId())
                    .claim("roles", roleCodes)
                    .issueTime(Date.from(now))
                    .expirationTime(Date.from(expiresAt))
                    .build();
            SignedJWT jwt = new SignedJWT(
                    new JWSHeader.Builder(JWSAlgorithm.HS256).type(JOSEObjectType.JWT).build(),
                    claims);
            jwt.sign(new MACSigner(requireSecret()));
            return jwt.serialize();
        } catch (JOSEException e) {
            throw new IllegalStateException("JWT 签发失败", e);
        }
    }

    public long expiresInSeconds() {
        return Duration.ofMinutes(expirationMinutes()).toSeconds();
    }

    /**
     * 解析并校验 JWT（签名 + 过期时间 + 签发者），供后续认证过滤器使用。
     */
    public ParsedToken parseToken(String token) {
        try {
            SignedJWT jwt = SignedJWT.parse(token);
            if (!jwt.verify(new MACVerifier(requireSecret()))) {
                throw new JwtException("JWT 签名无效");
            }
            JWTClaimsSet claims = jwt.getJWTClaimsSet();
            Date expiration = claims.getExpirationTime();
            if (expiration == null || expiration.toInstant().isBefore(Instant.now())) {
                throw new JwtException("JWT 已过期");
            }
            // 只接受本服务签发的令牌：iss 缺失或不是 ISSUER 一律拒绝
            if (!ISSUER.equals(claims.getIssuer())) {
                throw new JwtException("JWT 签发者无效");
            }
            return new ParsedToken(
                    claims.getLongClaim("uid"),
                    claims.getSubject(),
                    claims.getStringListClaim("roles"));
        } catch (ParseException | JOSEException e) {
            throw new JwtException("JWT 格式无效", e);
        }
    }

    private byte[] requireSecret() {
        String secret = properties.secret();
        if (secret == null || secret.isBlank()) {
            throw new IllegalStateException("JWT 密钥未配置：请在环境配置中设置 JWT_SECRET（至少 32 字节）");
        }
        byte[] bytes = secret.getBytes(StandardCharsets.UTF_8);
        if (bytes.length < MIN_SECRET_BYTES) {
            throw new IllegalStateException("JWT 密钥长度不足：JWT_SECRET 至少需要 " + MIN_SECRET_BYTES + " 字节");
        }
        return bytes;
    }

    private long expirationMinutes() {
        return properties.expirationMinutes() > 0 ? properties.expirationMinutes() : DEFAULT_EXPIRATION_MINUTES;
    }

    public record ParsedToken(Long userId, String username, List<String> roles) {
    }
}
