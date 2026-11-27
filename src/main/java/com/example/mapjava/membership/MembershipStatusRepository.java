package com.example.mapjava.membership;

import java.util.Optional;
import java.util.UUID;

public interface MembershipStatusRepository {

    // Persistent implementations lock the owning user for the surrounding transaction.
    default boolean lockUser(UUID userId) {
        return true;
    }

    Optional<MembershipStatus> findByUserId(UUID userId);

    MembershipStatus save(MembershipStatus status);
}
