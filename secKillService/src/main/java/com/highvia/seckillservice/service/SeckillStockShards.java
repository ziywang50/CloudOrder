package com.highvia.seckillservice.service;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.Cursor;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.ScanOptions;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Owns the Redis layout of flash-sale stock.
 *
 * <p>A product's flash-sale stock is split across N counters
 * ({@code seckill:stock:{productId}:0 .. :N-1}) so concurrent deductions for one hot
 * product spread over N keys instead of queuing on a single key. Each purchase starts at
 * the shard picked by hashing the user id and falls back to the other shards when that one
 * runs dry, so stock is never reported sold out while any shard still has units.
 *
 * <p>The shard count a sale was configured with is stored in
 * {@code seckill:activity:{productId}} under {@value #SHARD_COUNT_FIELD}. Listing, sync and
 * restore read that stored value. The purchase path uses the configured count and rejects the
 * request if it no longer matches the stored one, so changing {@code seckill.stock.shard-count}
 * requires re-running setProduct for live sales.
 */
@Service
public class SeckillStockShards {

    /** Activity hash field recording how many shards a sale was configured with. */
    public static final String SHARD_COUNT_FIELD = "shardCount";

    /**
     * Reservation hash field recording which shards a purchase drew from, as
     * {@code shard:quantity} pairs, e.g. {@code "2:1,3:1"}. Written by the purchase Lua script.
     */
    public static final String ALLOCATION_FIELD = "alloc";

    static final int MAX_SHARD_COUNT = 64;

    private static final String STOCK_PREFIX = "seckill:stock:";
    private static final String ACTIVITY_PREFIX = "seckill:activity:";

    /**
     * (Re)configures a sale atomically.
     * KEYS[1] activity hash, KEYS[2] legacy unsharded stock key, KEYS[3..] shard keys covering
     * the larger of the old and new shard counts, so shards left over from a previous setup are removed.
     * ARGV: stock, startTime, endTime, shardCount.
     * The first (stock % shardCount) shards get one extra unit.
     */
    private static final DefaultRedisScript<Long> INIT_SCRIPT = new DefaultRedisScript<>("""
            local stock = tonumber(ARGV[1])
            local shards = tonumber(ARGV[4])
            local base = math.floor(stock / shards)
            local remainder = stock % shards
            for i = 1, #KEYS - 2 do
                if i <= shards then
                    local value = base
                    if i <= remainder then value = base + 1 end
                    redis.call('SET', KEYS[i + 2], value)
                else
                    redis.call('DEL', KEYS[i + 2])
                end
            end
            redis.call('DEL', KEYS[2])
            redis.call('HSET', KEYS[1], 'startTime', ARGV[2], 'endTime', ARGV[3], 'shardCount', shards)
            return 1
            """, Long.class);

    /**
     * Lowers a product's flash-sale stock to the database level. Never raises it.
     * KEYS: every shard of one product. ARGV[1]: stock reported by the database.
     * Drains the fullest shards first so the remaining stock stays spread out.
     * Returns 1 adjusted, 0 nothing to do, -1 no shard exists.
     */
    private static final DefaultRedisScript<Long> SYNC_DOWN_SCRIPT = new DefaultRedisScript<>("""
            local dbStock = tonumber(ARGV[1])
            local values = redis.call('MGET', unpack(KEYS))
            local total = 0
            local present = false
            for i = 1, #KEYS do
                if values[i] then present = true end
                values[i] = tonumber(values[i]) or 0
                total = total + values[i]
            end
            if not present then return -1 end
            if dbStock >= total then return 0 end
            local order = {}
            for i = 1, #KEYS do order[i] = i end
            table.sort(order, function(a, b) return values[a] > values[b] end)
            local excess = total - dbStock
            for _, i in ipairs(order) do
                if excess <= 0 then break end
                local take = math.min(values[i], excess)
                if take > 0 then
                    redis.call('DECRBY', KEYS[i], take)
                    excess = excess - take
                end
            end
            return 1
            """, Long.class);

    /** A configured flash-sale product with its stock summed across shards. */
    public record ProductSnapshot(String productId, long stock, String startTime, String endTime) {
    }

    /** Units a reservation took from one shard. */
    public record ShardAllocation(int shard, int quantity) {
    }

    private final RedisTemplate<String, String> redisTemplate;
    private final int shardCount;

    public SeckillStockShards(RedisTemplate<String, String> redisTemplate,
                              @Value("${seckill.stock.shard-count:8}") int shardCount) {
        if (shardCount < 1 || shardCount > MAX_SHARD_COUNT) {
            throw new IllegalArgumentException("seckill.stock.shard-count must be between 1 and "
                    + MAX_SHARD_COUNT + ", got " + shardCount);
        }
        this.redisTemplate = redisTemplate;
        this.shardCount = shardCount;
    }

    public int shardCount() {
        return shardCount;
    }

    public String activityKey(String productId) {
        return ACTIVITY_PREFIX + productId;
    }

    public String shardKey(String productId, int shard) {
        return STOCK_PREFIX + productId + ":" + shard;
    }

    /** Shard keys for the configured shard count, in shard order. */
    public List<String> shardKeys(String productId) {
        return shardKeys(productId, shardCount);
    }

    public List<String> shardKeys(String productId, int count) {
        List<String> keys = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            keys.add(shardKey(productId, i));
        }
        return keys;
    }

    /** The shard a user's purchase starts from. Stable per user, so load spreads across users. */
    public int startShardFor(String userId) {
        return Math.floorMod(userId.hashCode(), shardCount);
    }

    /** Shard count a sale was configured with, or null if the product has no sharded flash sale. */
    public Integer storedShardCount(String productId) {
        return parseShardCount(redisTemplate.opsForHash().get(activityKey(productId), SHARD_COUNT_FIELD));
    }

    /** Splits {@code stock} across the configured shards and records the sale window and shard count. */
    public void initialize(String productId, int stock, long startTime, long endTime) {
        Integer previous = storedShardCount(productId);
        int keyCount = Math.max(shardCount, previous == null ? 0 : previous);
        List<String> keys = new ArrayList<>(keyCount + 2);
        keys.add(activityKey(productId));
        keys.add(STOCK_PREFIX + productId);
        keys.addAll(shardKeys(productId, keyCount));
        redisTemplate.execute(INIT_SCRIPT, keys,
                String.valueOf(stock),
                String.valueOf(startTime),
                String.valueOf(endTime),
                String.valueOf(shardCount));
    }

    /**
     * Lowers a product's flash-sale stock to {@code dbStock} if the database has less.
     *
     * @return 1 if adjusted, 0 if no change was needed, -1 if the product has no sharded flash sale
     */
    public long syncDown(String productId, long dbStock) {
        Integer stored = storedShardCount(productId);
        if (stored == null) {
            return -1;
        }
        Long result = redisTemplate.execute(SYNC_DOWN_SCRIPT, shardKeys(productId, stored), String.valueOf(dbStock));
        return result == null ? -1 : result;
    }

    /** Product ids that have a flash-sale activity configured. */
    public List<String> scanProductIds() {
        List<String> ids = new ArrayList<>();
        ScanOptions options = ScanOptions.scanOptions().match(ACTIVITY_PREFIX + "*").count(100).build();
        try (Cursor<String> cursor = redisTemplate.scan(options)) {
            cursor.forEachRemaining(key -> ids.add(key.substring(ACTIVITY_PREFIX.length())));
        }
        return ids;
    }

    /** All sharded flash-sale products with stock summed across their shards. Two pipelined round trips. */
    public List<ProductSnapshot> listProducts() {
        List<String> productIds = scanProductIds();
        if (productIds.isEmpty()) {
            return List.of();
        }

        List<Object> activities = redisTemplate.executePipelined((RedisCallback<Object>) connection -> {
            for (String pid : productIds) {
                connection.hashCommands().hGetAll(bytes(activityKey(pid)));
            }
            return null;
        });

        List<String> ids = new ArrayList<>();
        List<Map<?, ?>> windows = new ArrayList<>();
        List<Integer> counts = new ArrayList<>();
        for (int i = 0; i < productIds.size(); i++) {
            Map<?, ?> activity = (Map<?, ?>) activities.get(i);
            Integer count = activity == null ? null : parseShardCount(activity.get(SHARD_COUNT_FIELD));
            if (count == null) {
                continue; // configured before sharding; re-run setProduct to list it
            }
            ids.add(productIds.get(i));
            windows.add(activity);
            counts.add(count);
        }
        if (ids.isEmpty()) {
            return List.of();
        }

        List<Object> shardValues = redisTemplate.executePipelined((RedisCallback<Object>) connection -> {
            for (int i = 0; i < ids.size(); i++) {
                byte[][] keys = shardKeys(ids.get(i), counts.get(i)).stream()
                        .map(SeckillStockShards::bytes)
                        .toArray(byte[][]::new);
                connection.stringCommands().mGet(keys);
            }
            return null;
        });

        List<ProductSnapshot> products = new ArrayList<>(ids.size());
        for (int i = 0; i < ids.size(); i++) {
            long total = 0;
            for (Object value : (List<?>) shardValues.get(i)) {
                if (value != null) {
                    total += Long.parseLong(value.toString());
                }
            }
            Map<?, ?> window = windows.get(i);
            products.add(new ProductSnapshot(ids.get(i), total,
                    Objects.toString(window.get("startTime"), ""),
                    Objects.toString(window.get("endTime"), "")));
        }
        return products;
    }

    /**
     * Parses a reservation's {@value #ALLOCATION_FIELD} value. Reservations created before
     * sharding have none; their whole quantity goes back to shard 0.
     *
     * @throws IllegalArgumentException if the allocation is malformed
     */
    public static List<ShardAllocation> parseAllocation(String allocation, int legacyQuantity) {
        if (allocation == null || allocation.isBlank()) {
            return List.of(new ShardAllocation(0, legacyQuantity));
        }
        List<ShardAllocation> result = new ArrayList<>();
        for (String part : allocation.split(",")) {
            String[] pieces = part.split(":");
            if (pieces.length != 2) {
                throw new IllegalArgumentException("Malformed shard allocation: " + allocation);
            }
            int shard = Integer.parseInt(pieces[0].trim());
            int quantity = Integer.parseInt(pieces[1].trim());
            if (shard < 0 || shard >= MAX_SHARD_COUNT || quantity <= 0) {
                throw new IllegalArgumentException("Malformed shard allocation: " + allocation);
            }
            result.add(new ShardAllocation(shard, quantity));
        }
        return result;
    }

    private static Integer parseShardCount(Object value) {
        if (value == null) {
            return null;
        }
        try {
            int count = Integer.parseInt(value.toString());
            return count >= 1 && count <= MAX_SHARD_COUNT ? count : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static byte[] bytes(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }
}
