package com.tomato.dispatch.eval;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.tomato.dispatch.common.ApiException;
import com.tomato.dispatch.config.AppProperties;
import com.tomato.dispatch.domain.RiderProfile;
import com.tomato.dispatch.domain.Role;
import com.tomato.dispatch.domain.User;
import com.tomato.dispatch.eval.dto.EvalActorsRequest;
import com.tomato.dispatch.eval.dto.EvalActorsResponse;
import com.tomato.dispatch.eval.dto.EvalActorsResponse.EvalActor;
import com.tomato.dispatch.eval.dto.EvalActorsResponse.EvalRider;
import com.tomato.dispatch.repository.RiderProfileRepository;
import com.tomato.dispatch.repository.UserRepository;
import com.tomato.dispatch.riders.LocationStore;
import com.tomato.dispatch.security.JwtService;

@Service
public class EvalService {

    private final AppProperties properties;
    private final UserRepository userRepository;
    private final RiderProfileRepository riderProfileRepository;
    private final PasswordEncoder passwordEncoder;
    private final JwtService jwtService;
    private final LocationStore locationStore;
    private final Clock clock;

    public EvalService(AppProperties properties,
            UserRepository userRepository,
            RiderProfileRepository riderProfileRepository,
            PasswordEncoder passwordEncoder,
            JwtService jwtService,
            LocationStore locationStore,
            Clock clock) {
        this.properties = properties;
        this.userRepository = userRepository;
        this.riderProfileRepository = riderProfileRepository;
        this.passwordEncoder = passwordEncoder;
        this.jwtService = jwtService;
        this.locationStore = locationStore;
        this.clock = clock;
    }

    @Transactional
    public EvalActorsResponse createActors(EvalActorsRequest request) {
        if (!properties.eval().enabled()) {
            throw ApiException.notFound("EVAL_DISABLED", "Evaluation hooks are disabled on this deployment.");
        }

        int capacity = request.riderCapacity() != null ? request.riderCapacity() : 2;
        String batch = UUID.randomUUID().toString().substring(0, 8);
        String passwordHash = passwordEncoder.encode("EvalPass-" + batch + "!");
        Instant now = Instant.now(clock);

        List<EvalRider> riders = new ArrayList<>(request.riders());
        for (int i = 0; i < request.riders(); i++) {
            User user = saveUser("eval-rider-" + batch + "-" + i + "@tomato.test",
                    "Eval Rider " + i, Role.RIDER, passwordHash);

            RiderProfile profile = new RiderProfile();
            profile.setUserId(user.getId());
            profile.setCapacity(capacity);
            profile.setActiveOrders(0);
            riderProfileRepository.save(profile);

            if (request.near() != null) {
                double latOffset = ((i % 10) - 5) * 0.0005;
                double lngOffset = ((i / 10) - 5) * 0.0005;
                double lat = clamp(request.near().lat() + latOffset, -90.0, 90.0);
                double lng = clamp(request.near().lng() + lngOffset, -180.0, 180.0);
                locationStore.updateLocation(user.getId(), lat, lng, now);
            }
            riders.add(new EvalRider(user.getId(), jwtService.issue(user), capacity));
        }

        List<EvalActor> restaurants = new ArrayList<>(request.restaurants());
        for (int i = 0; i < request.restaurants(); i++) {
            User user = saveUser("eval-restaurant-" + batch + "-" + i + "@tomato.test",
                    "Eval Restaurant " + i, Role.RESTAURANT, passwordHash);
            restaurants.add(new EvalActor(user.getId(), jwtService.issue(user)));
        }

        List<EvalActor> customers = new ArrayList<>(request.customers());
        for (int i = 0; i < request.customers(); i++) {
            User user = saveUser("eval-customer-" + batch + "-" + i + "@tomato.test",
                    "Eval Customer " + i, Role.CUSTOMER, passwordHash);
            customers.add(new EvalActor(user.getId(), jwtService.issue(user)));
        }

        return new EvalActorsResponse(riders, restaurants, customers);
    }

    private User saveUser(String email, String fullName, Role role, String passwordHash) {
        User user = new User();
        user.setEmail(email);
        user.setFullName(fullName);
        user.setRole(role);
        user.setPasswordHash(passwordHash);
        user.setActive(true);
        return userRepository.save(user);
    }

    private double clamp(double value, double min, double max) {
        return Math.max(min, Math.min(max, value));
    }
}
