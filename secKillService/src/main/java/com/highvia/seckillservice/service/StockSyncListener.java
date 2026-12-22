package com.highvia.seckillservice.service;

import com.highvia.common.events.StockUpdatedEvent;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Service;

/**
 * Listens for stock updates from ProductService and atomically
 * adjusts the seckill Redis stock to stay in sync with the DB.
 *
 * Only adjusts downward — if DB stock drops below the Redis stock
 * (summed across the product's shards), Redis is lowered to match.
 * This prevents overselling when stock is reduced through non-seckill channels.
 * Uses DECRBY on the shards rather than SET so concurrent seckill deductions
 * are not overwritten.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class StockSyncListener {
    private final SeckillStockShards stockShards;

    @KafkaListener(topics = "stock-updated", containerFactory = "stockUpdatedListenerFactory")
    public void handleStockUpdated(StockUpdatedEvent event) {
        String productId = String.valueOf(event.getProductId());
        if (event.getNewStock() == null) {
            log.warn("Ignoring stock update without a stock value for product {}", productId);
            return;
        }

        if (stockShards.syncDown(productId, event.getNewStock()) == 1) {
            log.info("Seckill stock synced for product {}: set to {}", productId, event.getNewStock());
        }
    }
}
