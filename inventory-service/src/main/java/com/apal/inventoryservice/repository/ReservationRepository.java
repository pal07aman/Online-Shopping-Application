package com.apal.inventoryservice.repository;

import com.apal.inventoryservice.model.Reservation;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Optional;

public interface ReservationRepository extends JpaRepository<Reservation, Long> {

    Optional<Reservation> findByReservationKey(String reservationKey);

    /**
     * Locks the reservation row so concurrent releases serialise. Without this,
     * two releases both read the row and both try to delete it, and the loser
     * fails with a StaleStateException instead of quietly doing nothing.
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select r from Reservation r where r.reservationKey = :key")
    Optional<Reservation> findByReservationKeyForUpdate(@Param("key") String key);
}
