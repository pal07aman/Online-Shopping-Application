package com.apal.inventoryservice.service;

import com.apal.inventoryservice.dto.ReservationItem;
import com.apal.inventoryservice.dto.ReservationRequest;
import com.apal.inventoryservice.dto.ReservationResponse;
import com.apal.inventoryservice.model.Inventory;
import com.apal.inventoryservice.model.Reservation;
import com.apal.inventoryservice.repository.InventoryRepository;
import com.apal.inventoryservice.repository.ReservationRepository;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.DataIntegrityViolationException;

import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Unit tests for the reservation rules. The repositories are mocked, so these pin
 * down the business logic (all-or-nothing, idempotency, lock ordering) without a
 * database. The row locking itself is exercised end to end by scripts/smoke-test.sh.
 */
@ExtendWith(MockitoExtension.class)
class InventoryServiceTest {

    @Mock
    private InventoryRepository inventoryRepository;

    @Mock
    private ReservationRepository reservationRepository;

    @InjectMocks
    private InventoryService inventoryService;

    @Nested
    class Reserve {

        @Test
        void decrementsStockAndRecordsTheReservationWhenEveryLineFits() {
            Inventory iphone13 = stock("iphone_13", 10);
            when(reservationRepository.findByReservationKey("key-1")).thenReturn(Optional.empty());
            when(inventoryRepository.findBySkuCodeInForUpdate(List.of("iphone_13"))).thenReturn(List.of(iphone13));

            ReservationResponse response = inventoryService.reserve(request("key-1", item("iphone_13", 3)));

            assertThat(response.isSuccess()).isTrue();
            assertThat(response.getUnavailableSkuCodes()).isEmpty();
            assertThat(iphone13.getQuantity()).isEqualTo(7);

            Reservation saved = savedReservation();
            assertThat(saved.getReservationKey()).isEqualTo("key-1");
            assertThat(saved.isSuccessful()).isTrue();
            assertThat(saved.getReservedItems()).isEqualTo("iphone_13:3");
        }

        @Test
        void isAllOrNothingWhenOneLineCannotBeSatisfied() {
            Inventory iphone13 = stock("iphone_13", 10);
            Inventory iphone14 = stock("iphone_14", 0);
            when(reservationRepository.findByReservationKey("key-1")).thenReturn(Optional.empty());
            when(inventoryRepository.findBySkuCodeInForUpdate(List.of("iphone_13", "iphone_14")))
                    .thenReturn(List.of(iphone13, iphone14));

            ReservationResponse response = inventoryService.reserve(
                    request("key-1", item("iphone_13", 1), item("iphone_14", 1)));

            assertThat(response.isSuccess()).isFalse();
            assertThat(response.getUnavailableSkuCodes()).containsExactly("iphone_14");
            // The satisfiable line must not be decremented either.
            assertThat(iphone13.getQuantity()).isEqualTo(10);
            assertThat(iphone14.getQuantity()).isZero();

            Reservation saved = savedReservation();
            assertThat(saved.isSuccessful()).isFalse();
            assertThat(saved.getReservedItems()).isEmpty();
            assertThat(saved.getUnavailableSkuCodes()).isEqualTo("iphone_14");
        }

        @Test
        void treatsAnUnknownSkuAsUnavailable() {
            when(reservationRepository.findByReservationKey("key-1")).thenReturn(Optional.empty());
            when(inventoryRepository.findBySkuCodeInForUpdate(List.of("no_such_sku"))).thenReturn(List.of());

            ReservationResponse response = inventoryService.reserve(request("key-1", item("no_such_sku", 1)));

            assertThat(response.isSuccess()).isFalse();
            assertThat(response.getUnavailableSkuCodes()).containsExactly("no_such_sku");
        }

        @Test
        void treatsANullQuantityColumnAsOutOfStock() {
            when(reservationRepository.findByReservationKey("key-1")).thenReturn(Optional.empty());
            when(inventoryRepository.findBySkuCodeInForUpdate(List.of("iphone_13")))
                    .thenReturn(List.of(stock("iphone_13", null)));

            ReservationResponse response = inventoryService.reserve(request("key-1", item("iphone_13", 1)));

            assertThat(response.isSuccess()).isFalse();
        }

        @Test
        void sumsDuplicateLinesForTheSameSkuBeforeChecking() {
            // 2 + 3 = 5 requested against 4 in stock: each line alone would fit.
            Inventory iphone13 = stock("iphone_13", 4);
            when(reservationRepository.findByReservationKey("key-1")).thenReturn(Optional.empty());
            when(inventoryRepository.findBySkuCodeInForUpdate(List.of("iphone_13"))).thenReturn(List.of(iphone13));

            ReservationResponse response = inventoryService.reserve(
                    request("key-1", item("iphone_13", 2), item("iphone_13", 3)));

            assertThat(response.isSuccess()).isFalse();
            assertThat(iphone13.getQuantity()).isEqualTo(4);
        }

        @Test
        void locksRowsInSortedSkuOrderSoConcurrentReservationsCannotDeadlock() {
            when(reservationRepository.findByReservationKey("key-1")).thenReturn(Optional.empty());
            when(inventoryRepository.findBySkuCodeInForUpdate(anyList()))
                    .thenReturn(List.of(stock("a_sku", 5), stock("b_sku", 5)));

            inventoryService.reserve(request("key-1", item("b_sku", 1), item("a_sku", 1)));

            verify(inventoryRepository).findBySkuCodeInForUpdate(List.of("a_sku", "b_sku"));
        }

        @Test
        void replaysAnExistingKeyWithoutTouchingStock() {
            Reservation earlier = new Reservation();
            earlier.setReservationKey("key-1");
            earlier.setSuccessful(false);
            earlier.setUnavailableSkuCodes("iphone_14");
            when(reservationRepository.findByReservationKey("key-1")).thenReturn(Optional.of(earlier));

            ReservationResponse response = inventoryService.reserve(request("key-1", item("iphone_14", 1)));

            assertThat(response.isSuccess()).isFalse();
            assertThat(response.getUnavailableSkuCodes()).containsExactly("iphone_14");
            verify(inventoryRepository, never()).findBySkuCodeInForUpdate(anyList());
            verify(reservationRepository, never()).saveAndFlush(any());
        }

        @Test
        void signalsAConcurrentReplayWhenTheUniqueKeyConstraintFires() {
            when(reservationRepository.findByReservationKey("key-1")).thenReturn(Optional.empty());
            when(inventoryRepository.findBySkuCodeInForUpdate(List.of("iphone_13")))
                    .thenReturn(List.of(stock("iphone_13", 10)));
            when(reservationRepository.saveAndFlush(any()))
                    .thenThrow(new DataIntegrityViolationException("uk_reservation_key"));

            assertThatThrownBy(() -> inventoryService.reserve(request("key-1", item("iphone_13", 1))))
                    .isInstanceOf(InventoryService.ConcurrentReplayException.class)
                    .extracting(e -> ((InventoryService.ConcurrentReplayException) e).getReservationKey())
                    .isEqualTo("key-1");
        }

        @Test
        void doesNotRecordAnythingWhenNoKeyIsGiven() {
            Inventory iphone13 = stock("iphone_13", 10);
            when(inventoryRepository.findBySkuCodeInForUpdate(List.of("iphone_13"))).thenReturn(List.of(iphone13));

            ReservationResponse response = inventoryService.reserve(request(null, item("iphone_13", 2)));

            assertThat(response.isSuccess()).isTrue();
            assertThat(iphone13.getQuantity()).isEqualTo(8);
            verify(reservationRepository, never()).findByReservationKey(any());
            verify(reservationRepository, never()).saveAndFlush(any());
        }
    }

    @Nested
    class Replay {

        @Test
        void returnsTheStoredOutcome() {
            Reservation winner = new Reservation();
            winner.setSuccessful(true);
            winner.setUnavailableSkuCodes("");
            when(reservationRepository.findByReservationKey("key-1")).thenReturn(Optional.of(winner));

            ReservationResponse response = inventoryService.replay("key-1");

            assertThat(response.isSuccess()).isTrue();
            assertThat(response.getUnavailableSkuCodes()).isEmpty();
        }

        @Test
        void reportsFailureWhenNoOutcomeWasStored() {
            when(reservationRepository.findByReservationKey("key-1")).thenReturn(Optional.empty());

            assertThat(inventoryService.replay("key-1").isSuccess()).isFalse();
        }
    }

    @Nested
    class Release {

        @Test
        void givesBackExactlyWhatWasReservedAndDeletesTheRecord() {
            Reservation record = new Reservation();
            record.setReservationKey("key-1");
            record.setSuccessful(true);
            record.setReservedItems("iphone_13:3,iphone_15:2");
            Inventory iphone13 = stock("iphone_13", 7);
            Inventory iphone15 = stock("iphone_15", 0);
            when(reservationRepository.findByReservationKeyForUpdate("key-1")).thenReturn(Optional.of(record));
            when(inventoryRepository.findBySkuCodeInForUpdate(List.of("iphone_13", "iphone_15")))
                    .thenReturn(List.of(iphone13, iphone15));

            inventoryService.release(request("key-1"));

            assertThat(iphone13.getQuantity()).isEqualTo(10);
            assertThat(iphone15.getQuantity()).isEqualTo(2);
            verify(reservationRepository).delete(record);
        }

        @Test
        void isANoOpForAReservationThatWasRejected() {
            Reservation rejected = new Reservation();
            rejected.setSuccessful(false);
            when(reservationRepository.findByReservationKeyForUpdate("key-1")).thenReturn(Optional.of(rejected));

            inventoryService.release(request("key-1"));

            verify(inventoryRepository, never()).findBySkuCodeInForUpdate(anyList());
            verify(reservationRepository, never()).delete(any());
        }

        @Test
        void isANoOpWhenAlreadyReleased() {
            when(reservationRepository.findByReservationKeyForUpdate("key-1")).thenReturn(Optional.empty());

            inventoryService.release(request("key-1"));

            verify(inventoryRepository, never()).findBySkuCodeInForUpdate(anyList());
        }

        @Test
        void ignoresARequestWithoutAKey() {
            inventoryService.release(request(" "));

            verify(reservationRepository, never()).findByReservationKeyForUpdate(any());
        }
    }

    private Reservation savedReservation() {
        ArgumentCaptor<Reservation> captor = ArgumentCaptor.forClass(Reservation.class);
        verify(reservationRepository).saveAndFlush(captor.capture());
        return captor.getValue();
    }

    private static Inventory stock(String skuCode, Integer quantity) {
        return new Inventory(null, skuCode, quantity);
    }

    private static ReservationItem item(String skuCode, int quantity) {
        return new ReservationItem(skuCode, quantity);
    }

    private static ReservationRequest request(String key, ReservationItem... items) {
        return new ReservationRequest(key, List.of(items));
    }
}
