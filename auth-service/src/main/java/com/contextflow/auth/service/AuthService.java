package com.contextflow.auth.service;

import java.time.Instant;
import java.util.Locale;
import java.util.UUID;

import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.contextflow.auth.dto.LoginRequest;
import com.contextflow.auth.dto.RegisterTenantRequest;
import com.contextflow.auth.dto.TokenResponse;
import com.contextflow.auth.entity.RefreshToken;
import com.contextflow.auth.entity.Tenant;
import com.contextflow.auth.entity.TenantStatus;
import com.contextflow.auth.entity.User;
import com.contextflow.auth.entity.UserRole;
import com.contextflow.auth.entity.UserStatus;
import com.contextflow.auth.exception.InvalidCredentialsException;
import com.contextflow.auth.exception.InvalidTokenException;
import com.contextflow.auth.exception.TenantSlugAlreadyExistsException;
import com.contextflow.auth.exception.UserAlreadyExistsException;
import com.contextflow.auth.repository.RefreshTokenRepository;
import com.contextflow.auth.repository.TenantRepository;
import com.contextflow.auth.repository.UserRepository;

import io.jsonwebtoken.Claims;
import io.jsonwebtoken.JwtException;
import lombok.RequiredArgsConstructor;

@Service
@RequiredArgsConstructor
public class AuthService {

    private final TenantRepository tenantRepository;
    private final UserRepository userRepository;
    private final RefreshTokenRepository refreshTokenRepository;
    private final JwtService jwtService;
    private final PasswordEncoder passwordEncoder;

    @Transactional
    public TokenResponse register(RegisterTenantRequest request) {
        if (tenantRepository.existsBySlug(request.slug())) {
            throw new TenantSlugAlreadyExistsException("Slug already taken: " + request.slug());
        }

        String email = normalizeEmail(request.adminEmail());
        if (userRepository.existsByEmail(email)) {
            throw new UserAlreadyExistsException("An account with this email already exists");
        }

        Tenant tenant = new Tenant();
        tenant.setName(request.organizationName());
        tenant.setSlug(request.slug());
        tenant = tenantRepository.save(tenant);

        User admin = new User();
        admin.setTenant(tenant);
        admin.setEmail(email);
        admin.setPasswordHash(passwordEncoder.encode(request.adminPassword()));
        admin.setRole(UserRole.ADMIN);
        admin = userRepository.save(admin);

        return issueTokenPair(admin);
    }

    @Transactional
    public TokenResponse login(LoginRequest request) {
        User user = userRepository.findByEmail(normalizeEmail(request.email()))
                .orElseThrow(() -> new InvalidCredentialsException("Invalid email or password"));

        if (!passwordEncoder.matches(request.password(), user.getPasswordHash())) {
            throw new InvalidCredentialsException("Invalid email or password");
        }

        if (!isActive(user)) {
            throw new InvalidCredentialsException("Invalid email or password");
        }

        return issueTokenPair(user);
    }

    @Transactional
    public TokenResponse refresh(String rawRefreshToken) {
        String tokenHash = jwtService.hashRefreshToken(rawRefreshToken);

        User user = refreshTokenRepository.findUserIdByTokenHash(tokenHash)
                .flatMap(userRepository::findByIdForUpdate)
                .orElseThrow(() -> new InvalidTokenException("Invalid or expired refresh token"));

        // One conditional UPDATE decides the winner; reading then writing would let several callers in.
        if (refreshTokenRepository.consume(tokenHash, Instant.now()) != 1 || !isActive(user)) {
            throw new InvalidTokenException("Invalid or expired refresh token");
        }

        return issueTokenPair(user);
    }

    @Transactional
    public void logout(String accessToken) {
        Claims claims;
        try {
            claims = jwtService.extractClaims(accessToken);
        } catch (JwtException e) {
            return; // An invalid or expired token is already logged out
        }

        // Anything that fails below must reach the caller: a logout that did not happen is not a success.
        UUID userId = UUID.fromString(claims.getSubject());
        userRepository.findByIdForUpdate(userId);
        refreshTokenRepository.revokeAllForUser(userId);
        jwtService.blocklistToken(claims.getId(), claims.getExpiration().toInstant());
    }

    static String normalizeEmail(String email) {
        return email.toLowerCase(Locale.ROOT);
    }

    private static boolean isActive(User user) {
        return user.getStatus() == UserStatus.ACTIVE
                && user.getTenant().getStatus() == TenantStatus.ACTIVE;
    }

    private TokenResponse issueTokenPair(User user) {
        String accessToken = jwtService.generateAccessToken(user);

        String rawRefreshToken = jwtService.generateRawRefreshToken();
        String tokenHash = jwtService.hashRefreshToken(rawRefreshToken);

        RefreshToken refreshToken = new RefreshToken();
        refreshToken.setUser(user);
        refreshToken.setTokenHash(tokenHash);
        refreshToken.setExpiresAt(jwtService.refreshTokenExpiry());
        refreshTokenRepository.save(refreshToken);

        return TokenResponse.of(
                accessToken,
                rawRefreshToken,
                jwtService.accessTokenExpirySeconds(),
                user.getId(),
                user.getTenant().getId(),
                user.getRole().name()
        );
    }
}
