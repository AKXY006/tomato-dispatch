package com.tomato.dispatch.dispatch;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.test.context.ActiveProfiles;

import com.tomato.dispatch.common.ApiException;
import com.tomato.dispatch.domain.Assignment;
import com.tomato.dispatch.domain.Offer;
import com.tomato.dispatch.domain.OfferStatus;
import com.tomato.dispatch.domain.Order;
import com.tomato.dispatch.domain.OrderStatus;
import com.tomato.dispatch.domain.PaymentStatus;
import com.tomato.dispatch.domain.RiderProfile;
import com.tomato.dispatch.domain.Role;
import com.tomato.dispatch.domain.User;
import com.tomato.dispatch.repository.AssignmentRepository;
import com.tomato.dispatch.repository.OfferRepository;
import com.tomato.dispatch.repository.OrderRepository;
import com.tomato.dispatch.repository.RiderProfileRepository;
import com.tomato.dispatch.repository.UserRepository;
import com.tomato.dispatch.riders.InMemoryLocationStore;
import com.tomato.dispatch.security.AuthUser;

/**
 * G1 concurrency & race-condition integration tests:
 * <ul>
 *   <li>Concurrent accepts on the same offer produce strictly 1 winner.</li>
 *   <li>DB unique constraint blocks double active assignments for one order.</li>
 *   <li>Concurrent accepts for one rider never exceed capacity.</li>
 *   <li>Parallel dispatch workers create at most 1 pending offer per order.</li>
 *   <li>100 riders / 300 orders simulation: zero double assignments and zero
 *       capacity violations.</li>
 * </ul>
 */
@SpringBootTest
@ActiveProfiles("test")
class DispatchRaceTest {

    @Autowired
    private DispatchService dispatchService;

    @Autowired
    private InMemoryDispatchQueue dispatchQueue;

    @Autowired
    private InMemoryLocationStore locationStore;

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private RiderProfileRepository riderProfileRepository;

    @Autowired
    private OrderRepository orderRepository;

    @Autowired
    private OfferRepository offerRepository;

    @Autowired
    private AssignmentRepository assignmentRepository;

    @BeforeEach
    void clearStores() {
        locationStore.clear();
        dispatchQueue.clear();
    }

    @Test
    void concurrentAcceptsOnSameOfferProduceSingleWinner() throws Exception {
        UUID customerId = createUser(Role.CUSTOMER).getId();
        UUID restaurantId = createUser(Role.RESTAURANT).getId();
        User rider = createUser(Role.RIDER);
        createRiderProfile(rider.getId(), 3);
        locationStore.updateLocation(rider.getId(), 12.9716, 77.5946, Instant.now());

        Order order = createReadyOrder(customerId, restaurantId, 12.9716, 77.5946);
        Offer offer = dispatchService.tryDispatch(order.getId()).orElseThrow();
        AuthUser actor = new AuthUser(rider.getId(), rider.getEmail(), Role.RIDER);

        int threads = 10;
        AtomicInteger successes = new AtomicInteger();
        AtomicInteger conflicts = new AtomicInteger();
        runConcurrently(threads, () -> {
            try {
                dispatchService.acceptOffer(actor, rider.getId(), offer.getId());
                successes.incrementAndGet();
            } catch (ApiException ex) {
                assertEquals(409, ex.getStatus().value());
                conflicts.incrementAndGet();
            }
        });

        assertEquals(1, successes.get());
        assertEquals(threads - 1, conflicts.get());
        assertEquals(1, riderProfileRepository.findByUserId(rider.getId()).orElseThrow().getActiveOrders());
        assertTrue(assignmentRepository.findByOrderIdAndActiveTrue(order.getId()).isPresent());
    }

    @Test
    void databaseUniqueConstraintPreventsTwoActiveAssignmentsForSameOrder() throws Exception {
        UUID orderId = UUID.randomUUID();
        int threads = 10;
        AtomicInteger inserted = new AtomicInteger();
        AtomicInteger rejected = new AtomicInteger();

        runConcurrently(threads, () -> {
            Assignment assignment = new Assignment();
            assignment.setOrderId(orderId);
            assignment.setRiderId(UUID.randomUUID());
            assignment.setActive(true);
            assignment.setAcceptedAt(Instant.now());
            try {
                assignmentRepository.saveAndFlush(assignment);
                inserted.incrementAndGet();
            } catch (DataIntegrityViolationException ex) {
                rejected.incrementAndGet();
            }
        });

        assertEquals(1, inserted.get());
        assertEquals(threads - 1, rejected.get());
    }

    @Test
    void concurrentAcceptsNeverExceedRiderCapacity() throws Exception {
        UUID customerId = createUser(Role.CUSTOMER).getId();
        UUID restaurantId = createUser(Role.RESTAURANT).getId();
        User rider = createUser(Role.RIDER);
        createRiderProfile(rider.getId(), 2);
        AuthUser actor = new AuthUser(rider.getId(), rider.getEmail(), Role.RIDER);

        int offerCount = 10;
        List<Offer> offers = new ArrayList<>();
        Instant now = Instant.now();
        for (int i = 0; i < offerCount; i++) {
            Order order = createReadyOrder(customerId, restaurantId, 12.9716, 77.5946);
            Offer offer = new Offer();
            offer.setOrderId(order.getId());
            offer.setRiderId(rider.getId());
            offer.setStatus(OfferStatus.PENDING);
            offer.setCreatedAt(now);
            offer.setExpiresAt(now.plusSeconds(30));
            offers.add(offerRepository.saveAndFlush(offer));
        }

        AtomicInteger successes = new AtomicInteger();
        AtomicInteger capacityErrors = new AtomicInteger();
        runConcurrentlyIndexed(offerCount, idx -> {
            Offer offer = offers.get(idx);
            try {
                dispatchService.acceptOffer(actor, rider.getId(), offer.getId());
                successes.incrementAndGet();
            } catch (ApiException ex) {
                assertEquals("RIDER_AT_CAPACITY", ex.getCode());
                capacityErrors.incrementAndGet();
            }
        });

        assertEquals(2, successes.get());
        assertEquals(offerCount - 2, capacityErrors.get());
        assertEquals(2, riderProfileRepository.findByUserId(rider.getId()).orElseThrow().getActiveOrders());
        assertEquals(2, assignmentRepository.findByRiderIdAndActiveTrue(rider.getId()).size());
    }

    @Test
    void parallelDispatchWorkersCreateAtMostOnePendingOfferPerOrder() throws Exception {
        UUID customerId = createUser(Role.CUSTOMER).getId();
        UUID restaurantId = createUser(Role.RESTAURANT).getId();
        Instant now = Instant.now();
        for (int i = 0; i < 5; i++) {
            User rider = createUser(Role.RIDER);
            createRiderProfile(rider.getId(), 3);
            locationStore.updateLocation(rider.getId(), 12.9716 + i * 0.0005, 77.5946, now);
        }

        Order order = createReadyOrder(customerId, restaurantId, 12.9716, 77.5946);
        AtomicInteger created = new AtomicInteger();
        runConcurrently(8, () -> {
            if (dispatchService.tryDispatch(order.getId()).isPresent()) {
                created.incrementAndGet();
            }
        });

        assertEquals(1, created.get());
        assertEquals(1, offerRepository.findOfferedRiderIdsByOrderId(order.getId()).size());
    }

    @Test
    void hundredRidersThreeHundredOrdersSimulationHasZeroDoubleAssignmentAndZeroCapacityOverflow() throws Exception {
        int riderCount = 100;
        int riderCapacity = 3;
        int orderCount = 300;

        UUID customerId = createUser(Role.CUSTOMER).getId();
        UUID restaurantId = createUser(Role.RESTAURANT).getId();
        Instant now = Instant.now();

        Map<UUID, AuthUser> riderActors = new ConcurrentHashMap<>();
        List<UUID> riderIds = new ArrayList<>(riderCount);
        for (int i = 0; i < riderCount; i++) {
            User rider = createUser(Role.RIDER);
            createRiderProfile(rider.getId(), riderCapacity);
            // Spread 100 riders across a ~2km grid around city center
            double lat = 12.965 + (i / 10) * 0.0015;
            double lng = 77.588 + (i % 10) * 0.0015;
            locationStore.updateLocation(rider.getId(), lat, lng, now);
            riderIds.add(rider.getId());
            riderActors.put(rider.getId(), new AuthUser(rider.getId(), rider.getEmail(), Role.RIDER));
        }

        List<UUID> orderIds = new ArrayList<>(orderCount);
        for (int i = 0; i < orderCount; i++) {
            double lat = 12.965 + ((i * 7) % 10) * 0.0015;
            double lng = 77.588 + ((i * 3) % 10) * 0.0015;
            Order order = createReadyOrder(customerId, restaurantId, lat, lng);
            orderIds.add(order.getId());
            dispatchQueue.enqueue(order.getId());
        }

        // 4 parallel dispatch workers consume the queue and riders accept concurrently.
        AtomicInteger acceptedCount = new AtomicInteger();
        AtomicInteger doubleAssignAttempts = new AtomicInteger();
        long deadline = System.currentTimeMillis() + 30_000L;

        ExecutorService pool = Executors.newFixedThreadPool(4);
        try {
            List<Future<?>> workers = new ArrayList<>();
            for (int w = 0; w < 4; w++) {
                workers.add(pool.submit(() -> {
                    while (acceptedCount.get() < orderCount && System.currentTimeMillis() < deadline) {
                        List<DispatchMessage> batch = dispatchQueue.poll(10);
                        for (DispatchMessage message : batch) {
                            Offer offer = dispatchService.tryDispatch(message.orderId()).orElse(null);
                            if (offer != null) {
                                AuthUser actor = riderActors.get(offer.getRiderId());
                                try {
                                    dispatchService.acceptOffer(actor, offer.getRiderId(), offer.getId());
                                    acceptedCount.incrementAndGet();
                                } catch (ApiException ex) {
                                    if ("ORDER_ALREADY_ASSIGNED".equals(ex.getCode())) {
                                        doubleAssignAttempts.incrementAndGet();
                                    } else {
                                        // Re-queue on transient contention / capacity fill
                                        dispatchQueue.enqueue(message.orderId());
                                    }
                                }
                            } else {
                                Order current = orderRepository.findById(message.orderId()).orElse(null);
                                if (current != null && current.getStatus() == OrderStatus.READY
                                        && current.getRiderId() == null) {
                                    dispatchQueue.enqueue(message.orderId());
                                    try {
                                        Thread.sleep(5);
                                    } catch (InterruptedException ex) {
                                        Thread.currentThread().interrupt();
                                        break;
                                    }
                                }
                            }
                            dispatchQueue.acknowledge(message);
                        }
                    }
                }));
            }
            for (Future<?> worker : workers) {
                worker.get(35, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
        }

        assertEquals(orderCount, acceptedCount.get(), "Expected all 300 orders to be accepted");
        assertEquals(0, doubleAssignAttempts.get(), "Expected zero double-assignment attempts");

        // Verify every order has strictly one active assignment matching order.riderId
        for (UUID orderId : orderIds) {
            Order order = orderRepository.findById(orderId).orElseThrow();
            assertNotNull(order.getRiderId(), "Order " + orderId + " must have a rider");
            Assignment assignment = assignmentRepository.findByOrderIdAndActiveTrue(orderId).orElseThrow();
            assertEquals(order.getRiderId(), assignment.getRiderId());
        }

        // Verify no rider exceeded capacity and counters match active assignments
        int totalActive = 0;
        for (UUID riderId : riderIds) {
            RiderProfile profile = riderProfileRepository.findByUserId(riderId).orElseThrow();
            int assignedCount = assignmentRepository.findByRiderIdAndActiveTrue(riderId).size();
            assertTrue(profile.getActiveOrders() <= profile.getCapacity(),
                    "Rider exceeded capacity: " + profile.getActiveOrders() + "/" + profile.getCapacity());
            assertEquals(assignedCount, profile.getActiveOrders(),
                    "Rider active_orders counter drifted from assignments table");
            totalActive += assignedCount;
        }
        assertEquals(orderCount, totalActive);
    }

    private void runConcurrently(int threads, Runnable task) throws Exception {
        runConcurrentlyIndexed(threads, idx -> task.run());
    }

    @FunctionalInterface
    interface IndexedTask {
        void run(int index);
    }

    private void runConcurrentlyIndexed(int threads, IndexedTask task) throws Exception {
        ExecutorService executor = Executors.newFixedThreadPool(threads);
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<?>> futures = new ArrayList<>(threads);
        try {
            for (int i = 0; i < threads; i++) {
                final int idx = i;
                futures.add(executor.submit(() -> {
                    ready.countDown();
                    try {
                        start.await();
                    } catch (InterruptedException ex) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                    task.run(idx);
                }));
            }
            assertTrue(ready.await(5, TimeUnit.SECONDS));
            start.countDown();
            for (Future<?> future : futures) {
                future.get(15, TimeUnit.SECONDS);
            }
        } finally {
            executor.shutdownNow();
        }
    }

    private User createUser(Role role) {
        User user = new User();
        user.setEmail("race-" + UUID.randomUUID() + "@tomato.test");
        user.setPasswordHash("unused-hash");
        user.setFullName("Race " + role);
        user.setRole(role);
        return userRepository.saveAndFlush(user);
    }

    private void createRiderProfile(UUID riderId, int capacity) {
        RiderProfile profile = new RiderProfile();
        profile.setUserId(riderId);
        profile.setCapacity(capacity);
        profile.setActiveOrders(0);
        riderProfileRepository.saveAndFlush(profile);
    }

    private Order createReadyOrder(UUID customerId, UUID restaurantId, double lat, double lng) {
        Instant now = Instant.now();
        Order order = new Order();
        order.setCustomerId(customerId);
        order.setRestaurantId(restaurantId);
        order.setStatus(OrderStatus.READY);
        order.setPaymentStatus(PaymentStatus.SUCCEEDED);
        order.setTotal(new BigDecimal("299.00"));
        order.setIdempotencyKey("race-" + UUID.randomUUID());
        order.setRequestHash("0".repeat(64));
        order.setDropoffLat(lat);
        order.setDropoffLng(lng);
        order.setAcceptedAt(now);
        order.setReadyAt(now);
        return orderRepository.saveAndFlush(order);
    }
}
