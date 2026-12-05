package com.zhishu.support.auth;

import com.zhishu.support.auth.exception.AuthException;
import com.zhishu.support.auth.persistence.AuthRefreshToken;
import com.zhishu.support.auth.persistence.AuthRefreshTokenMapper;
import com.zhishu.support.auth.persistence.AuthSession;
import com.zhishu.support.auth.persistence.AuthSessionMapper;
import com.zhishu.support.auth.service.AuthService;
import com.zhishu.support.auth.service.JwtService;
import com.zhishu.support.common.security.LoginUser;
import com.zhishu.support.user.dto.UpdateUserRolesRequest;
import com.zhishu.support.user.dto.UpdateUserStatusRequest;
import com.zhishu.support.user.entity.AppUser;
import com.zhishu.support.user.mapper.AppUserMapper;
import com.zhishu.support.user.mapper.RoleMapper;
import com.zhishu.support.user.mapper.UserRoleMapper;
import com.zhishu.support.user.service.UserService;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.webmvc.test.autoconfigure.MockMvcPrint;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mockStatic;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Actual constraints, transactions and subsequent authentication remain enabled for every revocation. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.MOCK, properties = {
        "spring.profiles.active=test", "app.ticket.auto-close.enabled=false", "app.auth.cleanup.enabled=false"})
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
@Import(AuthIssuanceClockPostgresTests.ClockConfiguration.class)
@Testcontainers(disabledWithoutDocker = true)
class AuthRevocationClockPostgresTests {
    private static final String PASSWORD = "isolated-revocation-clock-password";
    @Container static final PostgreSQLContainer postgres = new PostgreSQLContainer(
            DockerImageName.parse("pgvector/pgvector:pg18").asCompatibleSubstituteFor("postgres"));

    @DynamicPropertySource static void properties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", postgres::getJdbcUrl);
        registry.add("spring.datasource.username", postgres::getUsername);
        registry.add("spring.datasource.password", postgres::getPassword);
        registry.add("spring.flyway.url", postgres::getJdbcUrl);
        registry.add("spring.flyway.user", postgres::getUsername);
        registry.add("spring.flyway.password", postgres::getPassword);
        registry.add("app.jwt.secret", () -> "isolated-revocation-clock-secret-0123456789");
        registry.add("app.jwt.expiration-minutes", () -> "480");
        registry.add("app.auth.session.absolute-lifetime", () -> "30d");
        registry.add("app.auth.session.idle-lifetime", () -> "7d");
        registry.add("app.auth.refresh-token.lifetime", () -> "7d");
    }

    @Autowired AuthIssuanceClockPostgresTests.SkewedClock clock;
    @Autowired AuthService auth;
    @Autowired JwtService jwt;
    @Autowired AuthSessionMapper sessions;
    @Autowired AuthRefreshTokenMapper tokens;
    @Autowired AppUserMapper users;
    @Autowired UserRoleMapper userRoles;
    @Autowired RoleMapper roles;
    @Autowired PasswordEncoder passwords;
    @Autowired UserService userService;
    @Autowired MockMvc mvc;

    @ParameterizedTest
    @CsvSource({"LOGOUT,50", "LOGOUT,2000", "HISTORY,50", "HISTORY,2000", "REPLAY,50", "REPLAY,2000",
            "REPLACE,50", "REPLACE,2000", "DISABLE,50", "DISABLE,2000", "ROLES,50", "ROLES,2000"})
    void allRevocationsUseDatabaseTimeWhenApplicationTimeLags(String action, long lagMillis) throws Exception {
        clock.offsetMillis = -lagMillis;
        AppUser user = createUser("CUSTOMER");
        AppUser admin = createUser("ADMIN");
        var principal = new LoginUser(admin.getId(), admin.getUsername(), List.of("ADMIN"));
        AuthService.LoginResult first = auth.login(user.getUsername(), PASSWORD, null);
        AuthService.LoginResult successor = auth.refresh(first.refreshCookieValue(), "192.0.2.77");
        UUID sid = jwt.parseToken(successor.response().accessToken()).sessionId();
        AuthRefreshToken active = tokens.findByHash(AuthService.hashRefreshToken(successor.refreshCookieValue()));
        // Model a host clock behind the just-issued database record. Also cover legacy calls
        // to now(UTC), which ignore the injected Clock. DB and JWT verification clocks stay real.
        OffsetDateTime laggingHostTime = active.getCreatedAt().minusNanos(lagMillis * 1_000_000);
        OffsetDateTime before = sessions.databaseTime();
        try (var hostTime = mockStatic(OffsetDateTime.class, CALLS_REAL_METHODS)) {
            hostTime.when(() -> OffsetDateTime.now(ZoneOffset.UTC)).thenReturn(laggingHostTime);
            switch (action) {
                case "LOGOUT" -> auth.logout(successor.refreshCookieValue(), null);
                case "HISTORY" -> auth.logout(first.refreshCookieValue(), null);
                case "REPLAY" -> assertThatThrownBy(() -> auth.refresh(first.refreshCookieValue(), "192.0.2.77"))
                        .isInstanceOfSatisfying(AuthException.class,
                                error -> assertThat(error.errorCode()).isEqualTo("REFRESH_INVALID"));
                case "REPLACE" -> {
                    var replacement = auth.login(user.getUsername(), PASSWORD, successor.refreshCookieValue());
                    assertThat(jwt.parseToken(replacement.response().accessToken()).sessionId()).isNotEqualTo(sid);
                }
                case "DISABLE" -> userService.setUserStatus(principal, user.getId(), new UpdateUserStatusRequest("DISABLED"));
                case "ROLES" -> userService.setUserRoles(principal, user.getId(), new UpdateUserRolesRequest(List.of("AGENT")));
                default -> throw new AssertionError(action);
            }
        }
        OffsetDateTime after = sessions.databaseTime();
        AuthSession revoked = sessions.selectById(sid);
        assertThat(revoked.getRevokedAt()).isBetween(before, after).isAfterOrEqualTo(active.getCreatedAt());
        AuthRefreshToken revokedToken = tokens.selectById(active.getId());
        assertThat(revokedToken.getState()).isEqualTo(AuthRefreshToken.REVOKED);
        assertThat(revokedToken.getRevokedAt()).isEqualTo(revoked.getRevokedAt());
        assertThat(tokens.findByHash(AuthService.hashRefreshToken(first.refreshCookieValue())).getState())
                .isEqualTo(AuthRefreshToken.USED);
        mvc.perform(get("/api/users/me").header(HttpHeaders.AUTHORIZATION,
                        "Bearer " + successor.response().accessToken())).andExpect(status().isUnauthorized());
        assertThatThrownBy(() -> auth.refresh(successor.refreshCookieValue(), "192.0.2.77"))
                .isInstanceOfSatisfying(AuthException.class,
                        error -> assertThat(error.errorCode()).isEqualTo("REFRESH_INVALID"));
    }

    private AppUser createUser(String role) {
        AppUser user = new AppUser();
        user.setUsername("rc_" + UUID.randomUUID());
        user.setPasswordHash(passwords.encode(PASSWORD));
        user.setStatus("ENABLED");
        users.insert(user);
        userRoles.bindRole(user.getId(), roles.findByCode(role).getId());
        return user;
    }
}
