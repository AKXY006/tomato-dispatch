package com.tomato.dispatch.repository;

import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;

import com.tomato.dispatch.domain.RiderProfile;

public interface RiderProfileRepository extends JpaRepository<RiderProfile, UUID> {

    Optional<RiderProfile> findByUserId(UUID userId);

    List<RiderProfile> findByUserIdIn(Collection<UUID> userIds);
}
