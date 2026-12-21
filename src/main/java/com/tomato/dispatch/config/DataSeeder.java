package com.tomato.dispatch.config;

import java.util.Locale;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import com.tomato.dispatch.domain.RiderProfile;
import com.tomato.dispatch.domain.Role;
import com.tomato.dispatch.domain.User;
import com.tomato.dispatch.repository.RiderProfileRepository;
import com.tomato.dispatch.repository.UserRepository;

/**
 * Creates the configured admin account and, when DEMO_SEED=true, a set of
 * documented demo accounts used by reviewers and automated checks.
 */
@Component
public class DataSeeder implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(DataSeeder.class);

    private final AppProperties properties;
    private final UserRepository userRepository;
    private final RiderProfileRepository riderProfileRepository;
    private final PasswordEncoder passwordEncoder;

    public DataSeeder(AppProperties properties,
            UserRepository userRepository,
            RiderProfileRepository riderProfileRepository,
            PasswordEncoder passwordEncoder) {
        this.properties = properties;
        this.userRepository = userRepository;
        this.riderProfileRepository = riderProfileRepository;
        this.passwordEncoder = passwordEncoder;
    }

    @Override
    public void run(ApplicationArguments args) {
        if (StringUtils.hasText(properties.admin().email()) && StringUtils.hasText(properties.admin().password())) {
            ensureUser(properties.admin().email(), properties.admin().password(), "Platform Admin", Role.ADMIN);
        }
        if (properties.demo() != null && properties.demo().enabled()) {
            String password = properties.demo().password();
            ensureUser("customer@tomato.test", password, "Demo Customer", Role.CUSTOMER);
            ensureUser("restaurant@tomato.test", password, "Demo Restaurant", Role.RESTAURANT);
            ensureUser("rider@tomato.test", password, "Demo Rider", Role.RIDER);
            ensureUser("admin@tomato.test", password, "Demo Admin", Role.ADMIN);
        }
    }

    private void ensureUser(String rawEmail, String password, String fullName, Role role) {
        String email = rawEmail.trim().toLowerCase(Locale.ROOT);
        User user = userRepository.findByEmailIgnoreCase(email).orElse(null);
        if (user == null) {
            if (password == null || password.length() < 8) {
                log.warn("Skipping seed for {}: password must be at least 8 characters", email);
                return;
            }
            user = new User();
            user.setEmail(email);
            user.setPasswordHash(passwordEncoder.encode(password));
            user.setFullName(fullName);
            user.setRole(role);
            user = userRepository.save(user);
            log.info("Seeded {} account {}", role, email);
        }
        if (role == Role.RIDER && riderProfileRepository.findByUserId(user.getId()).isEmpty()) {
            RiderProfile profile = new RiderProfile();
            profile.setUserId(user.getId());
            profile.setCapacity(properties.riders().capacity());
            profile.setActiveOrders(0);
            riderProfileRepository.save(profile);
        }
    }
}
