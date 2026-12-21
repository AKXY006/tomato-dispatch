package com.tomato.dispatch.auth;

import java.util.Locale;

import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.tomato.dispatch.auth.dto.AuthResponse;
import com.tomato.dispatch.auth.dto.LoginRequest;
import com.tomato.dispatch.auth.dto.RegisterRequest;
import com.tomato.dispatch.auth.dto.UserResponse;
import com.tomato.dispatch.common.ApiException;
import com.tomato.dispatch.config.AppProperties;
import com.tomato.dispatch.domain.RiderProfile;
import com.tomato.dispatch.domain.Role;
import com.tomato.dispatch.domain.User;
import com.tomato.dispatch.repository.RiderProfileRepository;
import com.tomato.dispatch.repository.UserRepository;
import com.tomato.dispatch.security.AuthUser;
import com.tomato.dispatch.security.JwtService;

@Service
public class AuthService {

    private final UserRepository userRepository;
    private final RiderProfileRepository riderProfileRepository;
    private final PasswordEncoder passwordEncoder;
    private final JwtService jwtService;
    private final AppProperties properties;

    public AuthService(UserRepository userRepository,
            RiderProfileRepository riderProfileRepository,
            PasswordEncoder passwordEncoder,
            JwtService jwtService,
            AppProperties properties) {
        this.userRepository = userRepository;
        this.riderProfileRepository = riderProfileRepository;
        this.passwordEncoder = passwordEncoder;
        this.jwtService = jwtService;
        this.properties = properties;
    }

    @Transactional
    public AuthResponse register(RegisterRequest request) {
        if (request.role() == Role.ADMIN) {
            throw ApiException.badRequest("ROLE_NOT_ALLOWED", "ADMIN accounts cannot be self-registered.");
        }
        String email = normalizeEmail(request.email());
        if (userRepository.existsByEmailIgnoreCase(email)) {
            throw ApiException.conflict("EMAIL_ALREADY_EXISTS", "An account with this email already exists.");
        }

        User user = new User();
        user.setEmail(email);
        user.setPasswordHash(passwordEncoder.encode(request.password()));
        user.setFullName(request.fullName().trim());
        user.setPhone(request.phone() == null || request.phone().isBlank() ? null : request.phone().trim());
        user.setRole(request.role());
        userRepository.save(user);
        if (user.getRole() == Role.RIDER) {
            RiderProfile profile = new RiderProfile();
            profile.setUserId(user.getId());
            profile.setCapacity(properties.riders().capacity());
            profile.setActiveOrders(0);
            riderProfileRepository.save(profile);
        }
        return tokenResponse(user);
    }

    @Transactional(readOnly = true)
    public AuthResponse login(LoginRequest request) {
        User user = userRepository.findByEmailIgnoreCase(normalizeEmail(request.email()))
                .orElseThrow(() -> ApiException.unauthorized("INVALID_CREDENTIALS",
                        "Email or password is incorrect."));
        if (!user.isActive() || !passwordEncoder.matches(request.password(), user.getPasswordHash())) {
            throw ApiException.unauthorized("INVALID_CREDENTIALS", "Email or password is incorrect.");
        }
        return tokenResponse(user);
    }

    @Transactional(readOnly = true)
    public UserResponse me(AuthUser principal) {
        return userRepository.findById(principal.id())
                .map(UserResponse::from)
                .orElseThrow(() -> ApiException.unauthorized("UNAUTHORIZED", "Account no longer exists."));
    }

    private AuthResponse tokenResponse(User user) {
        return new AuthResponse(
                jwtService.issue(user),
                "Bearer",
                jwtService.ttlSeconds(),
                UserResponse.from(user));
    }

    private String normalizeEmail(String email) {
        return email.trim().toLowerCase(Locale.ROOT);
    }
}
