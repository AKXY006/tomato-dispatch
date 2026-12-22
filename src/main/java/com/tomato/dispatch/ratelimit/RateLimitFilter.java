package com.tomato.dispatch.ratelimit;

import java.io.IOException;
import java.time.Duration;
import java.util.regex.Pattern;

import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import com.tomato.dispatch.common.ErrorResponseWriter;
import com.tomato.dispatch.security.AuthUser;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

/**
 * Applies fixed-window rate limits to abuse-prone write endpoints:
 * <ul>
 *   <li>{@code POST /api/auth/login} - per client IP (prevents credential stuffing)</li>
 *   <li>{@code POST /api/orders} - per authenticated customer</li>
 *   <li>{@code POST /api/riders/{id}/location} - per authenticated rider</li>
 *   <li>{@code POST /api/support/ask} - per authenticated user</li>
 * </ul>
 *
 * <p>The filter is ordered after the Spring Security chain, so the JWT filter
 * has already populated the authenticated principal. Rejected requests get
 * {@code 429 Too Many Requests}, a {@code Retry-After} header, the standard
 * error envelope with code {@code RATE_LIMITED}, and rate-limit headers.</p>
 */
@Component
@Order(Ordered.LOWEST_PRECEDENCE)
public class RateLimitFilter extends OncePerRequestFilter {

    private static final Pattern RIDER_LOCATION_PATH =
            Pattern.compile("^/api/riders/[^/]+/location$");

    private static final Duration PER_MINUTE = Duration.ofMinutes(1);
    private static final Duration PER_SECOND = Duration.ofSeconds(1);

    private final RateLimiter rateLimiter;
    private final RateLimitProperties properties;

    public RateLimitFilter(RateLimiter rateLimiter, RateLimitProperties properties) {
        this.rateLimiter = rateLimiter;
        this.properties = properties;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain filterChain)
            throws ServletException, IOException {
        if (!Boolean.TRUE.equals(properties.enabled())
                || !"POST".equalsIgnoreCase(request.getMethod())) {
            filterChain.doFilter(request, response);
            return;
        }

        Rule rule = resolveRule(request.getRequestURI());
        if (rule == null) {
            filterChain.doFilter(request, response);
            return;
        }

        String subject = "login".equals(rule.name())
                ? "ip:" + clientIp(request)
                : authenticatedSubject(request);
        String key = rule.name() + ":" + subject;

        RateLimitDecision decision = rateLimiter.tryAcquire(key, rule.limit(), rule.window());
        response.setHeader("X-RateLimit-Limit", Integer.toString(decision.limit()));
        response.setHeader("X-RateLimit-Remaining", Long.toString(decision.remaining()));
        response.setHeader("X-RateLimit-Reset", Long.toString(decision.resetEpochSeconds()));

        if (!decision.allowed()) {
            response.setHeader(HttpHeaders.RETRY_AFTER, Long.toString(decision.retryAfterSeconds()));
            ErrorResponseWriter.write(
                    response,
                    HttpStatus.TOO_MANY_REQUESTS,
                    "RATE_LIMITED",
                    "Rate limit exceeded for this endpoint. Retry after "
                            + decision.retryAfterSeconds() + " second(s).",
                    request.getRequestURI());
            return;
        }
        filterChain.doFilter(request, response);
    }

    private Rule resolveRule(String path) {
        if ("/api/auth/login".equals(path)) {
            return new Rule("login", properties.loginPerMinute(), PER_MINUTE);
        }
        if ("/api/orders".equals(path)) {
            return new Rule("orders", properties.ordersPerMinute(), PER_MINUTE);
        }
        if (RIDER_LOCATION_PATH.matcher(path).matches()) {
            return new Rule("location", properties.locationPerSecond(), PER_SECOND);
        }
        if ("/api/support/ask".equals(path)) {
            return new Rule("support", properties.supportPerMinute(), PER_MINUTE);
        }
        return null;
    }

    private String authenticatedSubject(HttpServletRequest request) {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication != null
                && authentication.isAuthenticated()
                && authentication.getPrincipal() instanceof AuthUser user) {
            return "user:" + user.id();
        }
        return "ip:" + clientIp(request);
    }

    private String clientIp(HttpServletRequest request) {
        String forwarded = request.getHeader("X-Forwarded-For");
        if (forwarded != null && !forwarded.isBlank()) {
            String first = forwarded.split(",")[0].trim();
            if (!first.isEmpty()) {
                return first;
            }
        }
        String realIp = request.getHeader("X-Real-IP");
        if (realIp != null && !realIp.isBlank()) {
            return realIp.trim();
        }
        return request.getRemoteAddr() == null ? "unknown" : request.getRemoteAddr();
    }

    private record Rule(String name, int limit, Duration window) {
    }
}
