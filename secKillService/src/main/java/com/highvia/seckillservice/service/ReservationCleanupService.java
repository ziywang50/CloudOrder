package com.highvia.seckillservice.service;

import com.highvia.seckillservice.service.SeckillStockShards.ShardAllocation;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.Cursor;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.ScanOptions;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.util.*;

/**
 * Reservation Cleanup Service for Flash Sale System
 *
 * Handles automatic cleanup of expired or abandoned flash sale reservations.
 * This service is critical for inventory management, ensuring that reserved
 * but uncommitted stock is returned to the available pool.
 *
 * Background Process:
 * - Runs every 60 seconds via Spring @Scheduled
 * - Scans all pending reservations across all products
 * - Identifies expired or orphaned reservations
 * - Atomically restores stock using Lua scripts
 *
 * Cleanup Triggers:
 * 1. Reservation TTL expired (Redis key no longer exists)
 * 2. Reservation timeout exceeded (expiresAt timestamp passed)
 *
 * This prevents inventory "leaks" where stock is deducted but never
 * converted to actual orders, which is critical for flash sale scenarios
 * where inventory is limited and high-demand.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class ReservationCleanupService {
    private final RedisTemplate<String, String> redisTemplate;
    private final SeckillStockShards stockShards;

    /**
     * Lua script for atomic stock restoration.
     * <p>
     * Returns each unit of an expired reservation to the shard it was taken from:
     * 1. Skips if the reservation or the user's deduction history entry is already gone
     * 2. Increments each shard by the quantity the reservation drew from it
     * 3. Removes the deduction history entry and the reservation
     * <p>
     * Using Lua guarantees these operations execute atomically, so a reservation
     * can be restored at most once even if several cleanup runs see it.
     * <p>
     * KEYS[1]: Deduction history key (product:deduction:{productId})
     * KEYS[2]: Reservation key (seckill:reservation:{uuid})
     * KEYS[3..]: Shard keys the reservation drew from (seckill:stock:{productId}:{shard})
     * ARGV[1]: User ID (field in deduction history hash)
     * ARGV[2..]: Quantity to return to each shard, aligned with KEYS[3..]
     * <p>
     * Returns: [status, restoredQuantity]
     * status 1: Restoration successful
     * status -1: Reservation or deduction history not found (already cleaned or never existed)
     */
    private static final String RESTORE_STOCK_LUA_SCRIPT =
    """
        local deductionHistoryKey = KEYS[1]
        local reservationKey = KEYS[2]
        local userId = ARGV[1]
        if redis.call('EXISTS', reservationKey) == 0 then
            return {-1, 0}
        end
        if not redis.call('HGET', deductionHistoryKey, userId) then
            return {-1, 0}
        end
        local restored = 0
        for i = 3, #KEYS do
            local quantity = tonumber(ARGV[i - 1])
            redis.call('INCRBY', KEYS[i], quantity)
            restored = restored + quantity
        end
        redis.call('HDEL', deductionHistoryKey, userId)
        redis.call('DEL', reservationKey)
        return {1, restored}
    """;

    private static final DefaultRedisScript<List> RESTORE_SCRIPT = new DefaultRedisScript<>(RESTORE_STOCK_LUA_SCRIPT, List.class);

    /**
     * Scheduled job for cleaning up expired flash sale reservations.
     * <p>
     * Execution Details:
     * - Frequency: Every 60 seconds (configurable via fixedRate)
     * - Scan Pattern: All keys matching "seckill:reservation:*"
     * - Thread Safety: Lua scripts ensure atomic operations
     * <p>
     * Cleanup Logic:
     * 1. For each reservation whose expiresAt has passed
     * 2. Read which shards it drew from (the reservation's alloc field;
     *    reservations created before sharding go back to shard 0)
     * 3. Atomically return the stock to those shards and remove the reservation
     *    and the user's deduction history entry
     */
    @Scheduled(fixedRate = 60000)
    public void cleanupExpiredReservations() {
        log.debug("Starting cleanup job");
        long now = System.currentTimeMillis() / 1000;
        ScanOptions scanOptions = ScanOptions.scanOptions().match("seckill:reservation:*").count(100).build();
        try (Cursor<String> cursor = redisTemplate.scan(scanOptions)) {
            if (!cursor.hasNext()) {
                log.debug("No reservation keys found");
                return;
            }
            while (cursor.hasNext()) {
                String reservationKey = cursor.next();
                try {
                    Map<Object, Object> reservationData = redisTemplate.opsForHash().entries(reservationKey);
                    if (reservationData.isEmpty()) continue;
                    long expiresAt = Long.parseLong(reservationData.get("expiresAt").toString());
                    if (now <= expiresAt) continue;
                    String productId = reservationData.get("productId").toString();
                    String userId = reservationData.get("userId").toString();
                    int quantity = Integer.parseInt(reservationData.get("quantity").toString());
                    Object allocation = reservationData.get(SeckillStockShards.ALLOCATION_FIELD);
                    List<ShardAllocation> shards = SeckillStockShards.parseAllocation(
                            allocation == null ? null : allocation.toString(), quantity);

                    List<String> keys = new ArrayList<>(shards.size() + 2);
                    keys.add("product:deduction:" + productId);
                    keys.add(reservationKey);
                    List<String> args = new ArrayList<>(shards.size() + 1);
                    args.add(userId);
                    for (ShardAllocation shard : shards) {
                        keys.add(stockShards.shardKey(productId, shard.shard()));
                        args.add(String.valueOf(shard.quantity()));
                    }

                    List<Long> result = redisTemplate.execute(RESTORE_SCRIPT, keys, args.toArray());

                    if (result != null && result.get(0) == 1) {
                        log.info("Cleaned expired reservation: product={}, user={}, restored={}, shards={}",
                                productId, userId, result.get(1), allocation);
                    }

                } catch (Exception e) {
                    log.error("Error processing reservation: {}", reservationKey, e);
                }
            }
        } catch (Exception e) {
            log.error("Fatal error in cleanup job", e);
        }
    }
}
