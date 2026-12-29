package com.contextflow.auth.controller;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.actuate.observability.AutoConfigureObservability;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import com.contextflow.auth.dto.CreateUserRequest;
import com.contextflow.auth.dto.LoginRequest;
import com.contextflow.auth.dto.RefreshTokenRequest;
import com.contextflow.auth.dto.RegisterTenantRequest;
import com.contextflow.auth.dto.TokenResponse;
import com.contextflow.auth.entity.UserRole;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
@AutoConfigureObservability // tests disable metrics export by default
@SuppressWarnings("resource") // Testcontainers lifecycle managed by JUnit Jupiter extension
class AuthControllerIntegrationTest {

    @Container
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("pgvector/pgvector:0.8.7-pg16")
            .withDatabaseName("contextflow")
            .withUsername("contextflow")
            .withPassword("contextflow")
            .withInitScript("init-test-db.sql");

    @Container
    static GenericContainer<?> redis = new GenericContainer<>("redis:7-alpine")
            .withExposedPorts(6379);

    @DynamicPropertySource
    static void overrideProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url",
                () -> postgres.getJdbcUrl() + "?currentSchema=auth");
        registry.add("spring.datasource.username", postgres::getUsername);
        registry.add("spring.datasource.password", postgres::getPassword);
        registry.add("spring.data.redis.host", redis::getHost);
        registry.add("spring.data.redis.port", redis::getFirstMappedPort);
        registry.add("jwt.secret", () -> "integration-test-secret-not-used-anywhere-else");
    }

    @Autowired
    private TestRestTemplate restTemplate;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private StringRedisTemplate redisTemplate;

    // ── Register ─────────────────────────────────────────────────────────────

    @Test
    void register_validRequest_returns201WithTokens() {
        RegisterTenantRequest req = uniqueRegisterRequest();

        ResponseEntity<TokenResponse> response = restTemplate.postForEntity(
                "/api/v1/auth/register", req, TokenResponse.class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        TokenResponse body = java.util.Objects.requireNonNull(response.getBody());
        assertThat(body.accessToken()).isNotBlank();
        assertThat(body.refreshToken()).isNotBlank();
        assertThat(body.tokenType()).isEqualTo("Bearer");
        assertThat(body.userId()).isNotNull();
        assertThat(body.tenantId()).isNotNull();
        assertThat(body.role()).isEqualTo("ADMIN");
    }

    @Test
    void register_duplicateEmail_returns409() {
        RegisterTenantRequest first = uniqueRegisterRequest();
        restTemplate.postForEntity("/api/v1/auth/register", first, TokenResponse.class);

        // Same email, different org
        RegisterTenantRequest dup = new RegisterTenantRequest(
                "Other Corp", "other-" + uniqueSlug(), first.adminEmail(), "password123");

        ResponseEntity<String> response = restTemplate.postForEntity(
                "/api/v1/auth/register", dup, String.class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
    }

    @Test
    void register_duplicateSlug_returns409() {
        RegisterTenantRequest first = uniqueRegisterRequest();
        restTemplate.postForEntity("/api/v1/auth/register", first, TokenResponse.class);

        // Same slug, different email
        RegisterTenantRequest dup = new RegisterTenantRequest(
                "Other Corp", first.slug(), "other-" + UUID.randomUUID() + "@test.com", "password123");

        ResponseEntity<String> response = restTemplate.postForEntity(
                "/api/v1/auth/register", dup, String.class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
    }

    @Test
    void register_invalidEmail_returns400() {
        RegisterTenantRequest req = new RegisterTenantRequest(
                "Corp", uniqueSlug(), "not-an-email", "password123");

        ResponseEntity<String> response = restTemplate.postForEntity(
                "/api/v1/auth/register", req, String.class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
    }

    // ── Login ─────────────────────────────────────────────────────────────────

    @Test
    void login_validCredentials_returns200WithTokens() {
        RegisterTenantRequest req = uniqueRegisterRequest();
        restTemplate.postForEntity("/api/v1/auth/register", req, TokenResponse.class);

        LoginRequest loginReq = new LoginRequest(req.adminEmail(), req.adminPassword());
        ResponseEntity<TokenResponse> response = restTemplate.postForEntity(
                "/api/v1/auth/login", loginReq, TokenResponse.class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(java.util.Objects.requireNonNull(response.getBody()).accessToken()).isNotBlank();
    }

    @Test
    void login_wrongPassword_returns401() {
        RegisterTenantRequest req = uniqueRegisterRequest();
        restTemplate.postForEntity("/api/v1/auth/register", req, TokenResponse.class);

        LoginRequest loginReq = new LoginRequest(req.adminEmail(), "wrongpassword");
        ResponseEntity<String> response = restTemplate.postForEntity(
                "/api/v1/auth/login", loginReq, String.class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    @Test
    void login_unknownEmail_returns401() {
        LoginRequest loginReq = new LoginRequest("nobody@test.com", "password123");
        ResponseEntity<String> response = restTemplate.postForEntity(
                "/api/v1/auth/login", loginReq, String.class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    @Test
    void login_ignoresTheCaseOfTheEmail() {
        String id = uniqueSlug();
        restTemplate.postForEntity("/api/v1/auth/register", new RegisterTenantRequest(
                "Corp", id, "Mixed." + id + "@Test.com", "password123"), TokenResponse.class);

        for (String email : List.of("mixed." + id + "@test.com", "MIXED." + id + "@TEST.COM")) {
            assertThat(restTemplate.postForEntity("/api/v1/auth/login", new LoginRequest(email, "password123"),
                    String.class).getStatusCode()).as(email).isEqualTo(HttpStatus.OK);
        }
    }

    // ── Refresh ───────────────────────────────────────────────────────────────

    @Test
    void refresh_validToken_returns200WithNewAccessToken() {
        TokenResponse tokens = register();

        RefreshTokenRequest req = new RefreshTokenRequest(tokens.refreshToken());
        ResponseEntity<TokenResponse> response = restTemplate.postForEntity(
                "/api/v1/auth/refresh", req, TokenResponse.class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        // New access token must differ from the original
        assertThat(java.util.Objects.requireNonNull(response.getBody()).accessToken())
                .isNotEqualTo(tokens.accessToken());
    }

    @Test
    void refresh_invalidToken_returns401() {
        RefreshTokenRequest req = new RefreshTokenRequest("not-a-valid-token");
        ResponseEntity<String> response = restTemplate.postForEntity(
                "/api/v1/auth/refresh", req, String.class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    @Test
    void refresh_tokenReuse_returns401() {
        TokenResponse tokens = register();
        RefreshTokenRequest req = new RefreshTokenRequest(tokens.refreshToken());

        // First refresh succeeds, rotating the token
        restTemplate.postForEntity("/api/v1/auth/refresh", req, TokenResponse.class);

        // Second use of the same refresh token is rejected (rotation invalidates old token)
        ResponseEntity<String> second = restTemplate.postForEntity(
                "/api/v1/auth/refresh", req, String.class);

        assertThat(second.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    @Test
    void refresh_expiredToken_returns401() {
        TokenResponse tokens = register();
        jdbc.update("UPDATE auth.refresh_tokens SET expires_at = now() - interval '1 second' WHERE user_id = ?",
                tokens.userId());

        assertThat(refresh(tokens.refreshToken())).isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    // ── Logout ────────────────────────────────────────────────────────────────

    @Test
    void logout_validToken_returns204() {
        TokenResponse tokens = register();

        HttpHeaders headers = new HttpHeaders();
        headers.set("Authorization", "Bearer " + tokens.accessToken());

        ResponseEntity<Void> response = restTemplate.exchange(
                "/api/v1/auth/logout", HttpMethod.POST,
                new HttpEntity<>(headers), Void.class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);
    }

    @Test
    void logout_revokesRefreshTokens() {
        TokenResponse tokens = register();
        restTemplate.exchange("/api/v1/auth/logout", HttpMethod.POST,
                new HttpEntity<>(bearer(tokens)), Void.class);

        assertThat(refresh(tokens.refreshToken())).isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    @Test
    void logout_blocksTheAccessToken() {
        TokenResponse tokens = register();
        int before = redisTemplate.keys("jwt:blocklist:*").size();
        restTemplate.exchange("/api/v1/auth/logout", HttpMethod.POST,
                new HttpEntity<>(bearer(tokens)), Void.class);

        assertThat(redisTemplate.keys("jwt:blocklist:*")).hasSize(before + 1);
        assertThat(restTemplate.exchange("/api/v1/tenants/users", HttpMethod.GET,
                new HttpEntity<>(bearer(tokens)), String.class).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    @Test
    void logoutDuringRefresh_leavesNoUsableRefreshToken() throws Exception {
        for (int round = 0; round < 30; round++) {
            TokenResponse tokens = register();
            CyclicBarrier start = new CyclicBarrier(2);
            try (ExecutorService pool = Executors.newFixedThreadPool(2)) {
                Future<?> refresh = pool.submit(() -> {
                    start.await();
                    return refresh(tokens.refreshToken());
                });
                Future<?> logout = pool.submit(() -> {
                    start.await();
                    return restTemplate.exchange("/api/v1/auth/logout", HttpMethod.POST,
                            new HttpEntity<>(bearer(tokens)), Void.class);
                });
                refresh.get();
                logout.get();
            }
            // Refreshing first and then logging out is fine; a token that survives the logout is not
            assertThat(jdbc.queryForObject("SELECT count(*) FROM auth.refresh_tokens WHERE user_id = ? AND NOT revoked",
                    Integer.class, tokens.userId())).as("round %d", round).isZero();
        }
    }

    // ── Account lockout ───────────────────────────────────────────────────────

    @Test
    void register_withSomeoneElsesEmail_doesNotBreakTheirLogin() {
        RegisterTenantRequest victim = uniqueRegisterRequest();
        restTemplate.postForEntity("/api/v1/auth/register", victim, TokenResponse.class);

        for (String email : List.of(victim.adminEmail(), victim.adminEmail().toUpperCase())) {
            HttpStatusCode attack = restTemplate.postForEntity("/api/v1/auth/register", new RegisterTenantRequest(
                    "Attacker", uniqueSlug(), email, "attacker-pass"), String.class).getStatusCode();

            assertThat(login(victim)).as("login after attack with %s", email).isEqualTo(HttpStatus.OK);
            assertThat(attack).isEqualTo(HttpStatus.CONFLICT);
        }
    }

    @Test
    void createUser_withEmailFromAnotherTenant_returns409() {
        RegisterTenantRequest other = uniqueRegisterRequest();
        restTemplate.postForEntity("/api/v1/auth/register", other, TokenResponse.class);

        ResponseEntity<String> response = restTemplate.exchange("/api/v1/tenants/users", HttpMethod.POST,
                new HttpEntity<>(new CreateUserRequest(other.adminEmail(), "password123", UserRole.VIEWER),
                        bearer(register())), String.class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(login(other)).isEqualTo(HttpStatus.OK);
    }

    @Test
    void register_sameEmailConcurrently_createsExactlyOneAccount() throws Exception {
        String email = "race-" + UUID.randomUUID() + "@test.com";
        List<HttpStatusCode> results = inParallel(8, () -> restTemplate.postForEntity("/api/v1/auth/register",
                new RegisterTenantRequest("Race", uniqueSlug(), email, "password123"), String.class).getStatusCode());

        assertThat(results).filteredOn(s -> s.equals(HttpStatus.CREATED)).hasSize(1);
        assertThat(results).filteredOn(s -> s.equals(HttpStatus.CONFLICT)).hasSize(7);
    }

    // ── Refresh races ─────────────────────────────────────────────────────────

    @Test
    void refresh_sameTokenConcurrently_succeedsExactlyOnce() throws Exception {
        for (int round = 0; round < 5; round++) {
            String token = register().refreshToken();
            List<HttpStatusCode> results = inParallel(8, () -> refresh(token));
            assertThat(results).as("round %d", round)
                    .filteredOn(s -> s.equals(HttpStatus.OK)).hasSize(1);
        }
    }

    // ── Account status and roles ──────────────────────────────────────────────

    @Test
    void inactiveUser_cannotLoginOrRefresh() {
        RegisterTenantRequest req = uniqueRegisterRequest();
        TokenResponse tokens = restTemplate.postForEntity(
                "/api/v1/auth/register", req, TokenResponse.class).getBody();
        jdbc.update("UPDATE auth.users SET status = 'INACTIVE' WHERE id = ?", tokens.userId());

        assertThat(login(req)).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(refresh(tokens.refreshToken())).isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    @Test
    void suspendedTenant_cannotLoginOrRefresh() {
        RegisterTenantRequest req = uniqueRegisterRequest();
        TokenResponse tokens = restTemplate.postForEntity(
                "/api/v1/auth/register", req, TokenResponse.class).getBody();
        jdbc.update("UPDATE auth.tenants SET status = 'SUSPENDED' WHERE id = ?", tokens.tenantId());

        assertThat(login(req)).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(refresh(tokens.refreshToken())).isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    @Test
    void viewer_listingUsers_returns403() {
        HttpHeaders admin = bearer(register());
        CreateUserRequest viewer = new CreateUserRequest(
                "viewer-" + UUID.randomUUID() + "@test.com", "password123", UserRole.VIEWER);
        restTemplate.exchange("/api/v1/tenants/users", HttpMethod.POST,
                new HttpEntity<>(viewer, admin), String.class);
        TokenResponse viewerTokens = restTemplate.postForEntity("/api/v1/auth/login",
                new LoginRequest(viewer.email(), viewer.password()), TokenResponse.class).getBody();

        ResponseEntity<String> response = restTemplate.exchange("/api/v1/tenants/users", HttpMethod.GET,
                new HttpEntity<>(bearer(viewerTokens)), String.class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
    }

    @Test
    void noToken_returns401_andPrometheusIsScrapable() {
        assertThat(restTemplate.getForEntity("/api/v1/tenants/users", String.class).getStatusCode())
                .isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(restTemplate.getForEntity("/actuator/prometheus", String.class).getStatusCode())
                .isEqualTo(HttpStatus.OK);
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    private TokenResponse register() {
        return restTemplate.postForEntity(
                "/api/v1/auth/register", uniqueRegisterRequest(), TokenResponse.class
        ).getBody();
    }

    private RegisterTenantRequest uniqueRegisterRequest() {
        String id = UUID.randomUUID().toString().substring(0, 8);
        return new RegisterTenantRequest(
                "Test Corp " + id,
                "corp-" + id,
                "admin-" + id + "@test.com",
                "password123"
        );
    }

    private HttpStatusCode login(RegisterTenantRequest account) {
        return restTemplate.postForEntity("/api/v1/auth/login",
                new LoginRequest(account.adminEmail(), account.adminPassword()), String.class).getStatusCode();
    }

    private HttpStatusCode refresh(String refreshToken) {
        return restTemplate.postForEntity("/api/v1/auth/refresh",
                new RefreshTokenRequest(refreshToken), String.class).getStatusCode();
    }

    private static HttpHeaders bearer(TokenResponse tokens) {
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(tokens.accessToken());
        return headers;
    }

    /** Releases all callers from one barrier so they really do overlap. */
    private static <T> List<T> inParallel(int callers, Callable<T> call) throws Exception {
        CyclicBarrier start = new CyclicBarrier(callers);
        try (ExecutorService pool = Executors.newFixedThreadPool(callers)) {
            List<Future<T>> futures = new ArrayList<>();
            for (int i = 0; i < callers; i++) {
                futures.add(pool.submit(() -> {
                    start.await();
                    return call.call();
                }));
            }
            List<T> results = new ArrayList<>();
            for (Future<T> future : futures) {
                results.add(future.get());
            }
            return results;
        }
    }

    private String uniqueSlug() {
        return "slug-" + UUID.randomUUID().toString().substring(0, 8);
    }
}
