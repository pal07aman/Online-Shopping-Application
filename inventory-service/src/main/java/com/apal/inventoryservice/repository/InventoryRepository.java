package com.apal.inventoryservice.repository;

import com.apal.inventoryservice.model.Inventory;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;

public interface InventoryRepository extends JpaRepository<Inventory,Long> {

    List<Inventory> findBySkuCodeIn(List<String> skuCode);

    /**
     * Same lookup, but takes a write lock on the matched rows (SELECT ... FOR
     * UPDATE). Concurrent reservations for the same SKU serialise here instead of
     * both reading the old quantity and both deciding there is enough stock.
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select i from Inventory i where i.skuCode in :skuCodes")
    List<Inventory> findBySkuCodeInForUpdate(@Param("skuCodes") List<String> skuCodes);
}
