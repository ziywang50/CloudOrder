package com.highvia.seckillservice;

import com.highvia.common.events.StockUpdatedEvent;
import com.highvia.seckillservice.Controller.SecKillController;
import com.highvia.seckillservice.dto.SeckillRequest;
import com.highvia.seckillservice.dto.SeckillResponse;
import com.highvia.seckillservice.service.ReservationCleanupService;
import com.highvia.seckillservice.service.SeckillStockShards;
import com.highvia.seckillservice.service.StockSyncListener;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.serializer.StringRedisSerializer;
import org.springframework.http.ResponseEntity;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/** Temporary verification against a throwaway Redis on localhost:6391. Deleted after the run. */
class SeckillShardingVerificationTest {

    static LettuceConnectionFactory factory;
    static RedisTemplate<String, String> redis;

    @BeforeAll
    static void connect() {
        factory = new LettuceConnectionFactory(new RedisStandaloneConfiguration("localhost", 6391));
        factory.afterPropertiesSet();
        redis = new RedisTemplate<>();
        redis.setConnectionFactory(factory);
        StringRedisSerializer s = new StringRedisSerializer();
        redis.setKeySerializer(s);
        redis.setValueSerializer(s);
        redis.setHashKeySerializer(s);
        redis.setHashValueSerializer(s);
        redis.afterPropertiesSet();
    }

    @AfterAll
    static void close() {
        factory.destroy();
    }

    @BeforeEach
    void flush() {
        redis.execute((org.springframework.data.redis.core.RedisCallback<Object>) c -> {
            c.serverCommands().flushDb();
            return null;
        });
    }

    long now() { return System.currentTimeMillis() / 1000; }

    SeckillStockShards shards(int n) { return new SeckillStockShards(redis, n); }

    SecKillController controller(SeckillStockShards s) { return new SecKillController(redis, null, null, s); }

    List<Integer> shardValues(SeckillStockShards s, String pid, int n) {
        List<Integer> out = new ArrayList<>();
        for (String v : redis.opsForValue().multiGet(s.shardKeys(pid, n))) {
            out.add(v == null ? null : Integer.parseInt(v));
        }
        return out;
    }

    int total(SeckillStockShards s, String pid, int n) {
        return shardValues(s, pid, n).stream().mapToInt(v -> v == null ? 0 : v).sum();
    }

    String userWithStartShard(SeckillStockShards s, int shard) {
        for (int i = 0; ; i++) {
            String u = "user-" + i;
            if (s.startShardFor(u) == shard) return u;
        }
    }

    SeckillResponse buy(SecKillController c, String pid, int qty, String user) {
        ResponseEntity<SeckillResponse> r = c.secKill(new SeckillRequest(pid, qty), user);
        return r.getBody();
    }

    String reservationKey(SeckillResponse r) { return "seckill:reservation:" + r.reservationId(); }

    // ---------- init ----------

    @Test
    void initSplitsStockWithRemainderAndRemovesLegacyKey() {
        SeckillStockShards s = shards(4);
        redis.opsForValue().set("seckill:stock:1001", "99"); // legacy unsharded key
        s.initialize("1001", 10, now() - 10, now() + 3600);

        assertThat(shardValues(s, "1001", 4)).containsExactly(3, 3, 2, 2);
        assertThat(redis.hasKey("seckill:stock:1001")).isFalse();
        assertThat(s.storedShardCount("1001")).isEqualTo(4);
    }

    @Test
    void reinitWithFewerShardsDeletesStaleShards() {
        shards(8).initialize("1002", 80, now() - 10, now() + 3600);
        SeckillStockShards four = shards(4);
        four.initialize("1002", 8, now() - 10, now() + 3600);

        assertThat(shardValues(four, "1002", 8)).containsExactly(2, 2, 2, 2, null, null, null, null);
        assertThat(four.storedShardCount("1002")).isEqualTo(4);
    }

    @Test
    void zeroStockInitWorks() {
        SeckillStockShards s = shards(4);
        s.initialize("1003", 0, now() - 10, now() + 3600);
        assertThat(shardValues(s, "1003", 4)).containsExactly(0, 0, 0, 0);
        assertThat(buy(controller(s), "1003", 1, "u").message()).isEqualTo("Insufficient stock");
    }

    // ---------- purchase ----------

    @Test
    void purchaseUsesUsersOwnShardWhenItHasStock() {
        SeckillStockShards s = shards(8);
        s.initialize("2001", 80, now() - 10, now() + 3600);
        String user = userWithStartShard(s, 5);

        SeckillResponse r = buy(controller(s), "2001", 1, user);

        assertThat(r.success()).isTrue();
        assertThat(shardValues(s, "2001", 8)).containsExactly(10, 10, 10, 10, 10, 9, 10, 10);
        assertThat(redis.opsForHash().get(reservationKey(r), "alloc")).isEqualTo("5:1");
        assertThat(redis.opsForHash().get("product:deduction:2001", user)).isEqualTo("1");
    }

    @Test
    void purchaseFallsBackAndWrapsWhenUsersShardIsEmpty() {
        SeckillStockShards s = shards(4);
        s.initialize("2002", 3, now() - 10, now() + 3600); // [1,1,1,0]
        String user = userWithStartShard(s, 3);           // shard 3 is empty

        SeckillResponse r = buy(controller(s), "2002", 1, user);

        assertThat(r.success()).isTrue();
        assertThat(shardValues(s, "2002", 4)).containsExactly(0, 1, 1, 0);
        assertThat(redis.opsForHash().get(reservationKey(r), "alloc")).isEqualTo("0:1");
    }

    @Test
    void purchaseSpansMultipleShards() {
        SeckillStockShards s = shards(4);
        s.initialize("2003", 4, now() - 10, now() + 3600); // [1,1,1,1]
        String user = userWithStartShard(s, 2);

        SeckillResponse r = buy(controller(s), "2003", 3, user);

        assertThat(r.success()).isTrue();
        assertThat(shardValues(s, "2003", 4)).containsExactly(0, 1, 0, 0);
        assertThat(redis.opsForHash().get(reservationKey(r), "alloc")).isEqualTo("2:1,3:1,0:1");
        assertThat(redis.opsForHash().get(reservationKey(r), "quantity")).isEqualTo("3");
    }

    @Test
    void insufficientTotalStockLeavesShardsUntouched() {
        SeckillStockShards s = shards(4);
        s.initialize("2004", 3, now() - 10, now() + 3600);

        SeckillResponse r = buy(controller(s), "2004", 4, "u1");

        assertThat(r.success()).isFalse();
        assertThat(r.message()).isEqualTo("Insufficient stock");
        assertThat(shardValues(s, "2004", 4)).containsExactly(1, 1, 1, 0);
        assertThat(redis.hasKey("product:deduction:2004")).isFalse();
    }

    @Test
    void secondPurchaseBySameUserIsRejected() {
        SeckillStockShards s = shards(4);
        s.initialize("2005", 10, now() - 10, now() + 3600);
        SecKillController c = controller(s);

        assertThat(buy(c, "2005", 1, "u1").success()).isTrue();
        SeckillResponse second = buy(c, "2005", 1, "u1");

        assertThat(second.success()).isFalse();
        assertThat(second.message()).startsWith("Already purchased");
        assertThat(total(s, "2005", 4)).isEqualTo(9);
    }

    @Test
    void timeWindowAndUnknownProductCodes() {
        SeckillStockShards s = shards(4);
        SecKillController c = controller(s);
        s.initialize("2006", 10, now() + 3600, now() + 7200);
        s.initialize("2007", 10, now() - 7200, now() - 3600);

        assertThat(buy(c, "2006", 1, "u").message()).isEqualTo("Seckill not started");
        assertThat(buy(c, "2007", 1, "u").message()).isEqualTo("Seckill finished");
        assertThat(buy(c, "9999", 1, "u").message()).isEqualTo("Not a seckill product");
    }

    @Test
    void saleConfiguredBeforeShardingIsNotPurchasable() {
        SeckillStockShards s = shards(4);
        redis.opsForValue().set("seckill:stock:2008", "10");
        redis.opsForHash().putAll("seckill:activity:2008",
                Map.of("startTime", String.valueOf(now() - 10), "endTime", String.valueOf(now() + 3600)));

        SeckillResponse r = buy(controller(s), "2008", 1, "u");

        assertThat(r.message()).isEqualTo("Not a seckill product");
        assertThat(redis.opsForValue().get("seckill:stock:2008")).isEqualTo("10");
    }

    @Test
    void shardCountMismatchIsRejectedWithoutDeducting() {
        shards(8).initialize("2009", 80, now() - 10, now() + 3600);
        SeckillStockShards four = shards(4);

        ResponseEntity<SeckillResponse> r = controller(four).secKill(new SeckillRequest("2009", 1), "u");

        assertThat(r.getStatusCode().value()).isEqualTo(503);
        assertThat(total(four, "2009", 8)).isEqualTo(80);
    }

    @Test
    void nonPositiveQuantityIsRejected() {
        SeckillStockShards s = shards(4);
        s.initialize("2010", 10, now() - 10, now() + 3600);
        SecKillController c = controller(s);

        assertThat(c.secKill(new SeckillRequest("2010", 0), "u").getStatusCode().value()).isEqualTo(400);
        assertThat(c.secKill(new SeckillRequest("2010", -3), "u").getStatusCode().value()).isEqualTo(400);
        assertThat(c.secKill(new SeckillRequest("2010", null), "u").getStatusCode().value()).isEqualTo(400);
        assertThat(total(s, "2010", 4)).isEqualTo(10);
    }

    @Test
    void concurrentBuyersNeverOversell() throws Exception {
        SeckillStockShards s = shards(8);
        s.initialize("3001", 100, now() - 10, now() + 3600);
        SecKillController c = controller(s);
        ExecutorService pool = Executors.newFixedThreadPool(32);
        AtomicInteger ok = new AtomicInteger();
        AtomicInteger soldOut = new AtomicInteger();
        CountDownLatch start = new CountDownLatch(1);
        List<Future<?>> futures = new ArrayList<>();
        for (int i = 0; i < 400; i++) {
            String user = "buyer-" + i;
            futures.add(pool.submit(() -> {
                start.await();
                SeckillResponse r = buy(c, "3001", 1, user);
                if (Boolean.TRUE.equals(r.success())) ok.incrementAndGet();
                else if ("Insufficient stock".equals(r.message())) soldOut.incrementAndGet();
                return null;
            }));
        }
        start.countDown();
        for (Future<?> f : futures) f.get(60, TimeUnit.SECONDS);
        pool.shutdown();

        assertThat(ok.get()).isEqualTo(100);
        assertThat(soldOut.get()).isEqualTo(300);
        assertThat(shardValues(s, "3001", 8)).allMatch(v -> v == 0);
        assertThat(redis.opsForHash().size("product:deduction:3001")).isEqualTo(100);
    }

    // ---------- cleanup / restore ----------

    @Test
    void expiredReservationReturnsStockToTheShardsItCameFrom() {
        SeckillStockShards s = shards(4);
        s.initialize("4001", 4, now() - 10, now() + 3600); // [1,1,1,1]
        String user = userWithStartShard(s, 2);
        SeckillResponse r = buy(controller(s), "4001", 2, user); // takes 2:1,3:1
        assertThat(shardValues(s, "4001", 4)).containsExactly(1, 1, 0, 0);

        redis.opsForHash().put(reservationKey(r), "expiresAt", String.valueOf(now() - 1));
        ReservationCleanupService cleanup = new ReservationCleanupService(redis, s);
        cleanup.cleanupExpiredReservations();

        assertThat(shardValues(s, "4001", 4)).containsExactly(1, 1, 1, 1);
        assertThat(redis.hasKey(reservationKey(r))).isFalse();
        assertThat(redis.opsForHash().hasKey("product:deduction:4001", user)).isFalse();

        cleanup.cleanupExpiredReservations(); // second run must not restore again
        assertThat(shardValues(s, "4001", 4)).containsExactly(1, 1, 1, 1);
    }

    @Test
    void unexpiredReservationIsLeftAlone() {
        SeckillStockShards s = shards(4);
        s.initialize("4002", 4, now() - 10, now() + 3600);
        SeckillResponse r = buy(controller(s), "4002", 1, "u");

        new ReservationCleanupService(redis, s).cleanupExpiredReservations();

        assertThat(total(s, "4002", 4)).isEqualTo(3);
        assertThat(redis.hasKey(reservationKey(r))).isTrue();
    }

    @Test
    void preShardingReservationIsRestoredToShardZero() {
        SeckillStockShards s = shards(4);
        s.initialize("4003", 4, now() - 10, now() + 3600);
        redis.opsForHash().put("product:deduction:4003", "old-user", "2");
        redis.opsForHash().putAll("seckill:reservation:legacy-1", Map.of(
                "userId", "old-user", "productId", "4003", "quantity", "2",
                "expiresAt", String.valueOf(now() - 1)));

        new ReservationCleanupService(redis, s).cleanupExpiredReservations();

        assertThat(shardValues(s, "4003", 4)).containsExactly(3, 1, 1, 1);
        assertThat(redis.hasKey("seckill:reservation:legacy-1")).isFalse();
    }

    @Test
    void reservationWithoutDeductionEntryIsNotRestored() {
        SeckillStockShards s = shards(4);
        s.initialize("4004", 4, now() - 10, now() + 3600);
        SeckillResponse r = buy(controller(s), "4004", 1, "u");
        // confirm path removes the deduction entry; a leftover reservation must not give stock back
        redis.opsForHash().delete("product:deduction:4004", "u");
        redis.opsForHash().put(reservationKey(r), "expiresAt", String.valueOf(now() - 1));

        new ReservationCleanupService(redis, s).cleanupExpiredReservations();

        assertThat(total(s, "4004", 4)).isEqualTo(3);
    }

    // ---------- sync down ----------

    @Test
    void syncDownLowersTotalToDbLevelDrainingFullestShardsFirst() {
        SeckillStockShards s = shards(4);
        s.initialize("5001", 4, now() - 10, now() + 3600);
        List<String> keys = s.shardKeys("5001");
        redis.opsForValue().set(keys.get(0), "5");
        redis.opsForValue().set(keys.get(1), "3");
        redis.opsForValue().set(keys.get(2), "2");
        redis.opsForValue().set(keys.get(3), "0");

        new StockSyncListener(s).handleStockUpdated(new StockUpdatedEvent(5001L, 4, System.currentTimeMillis()));

        assertThat(shardValues(s, "5001", 4)).containsExactly(0, 2, 2, 0);
    }

    @Test
    void syncDownNeverRaisesAndIgnoresUnknownProducts() {
        SeckillStockShards s = shards(4);
        s.initialize("5002", 8, now() - 10, now() + 3600);

        assertThat(s.syncDown("5002", 100)).isEqualTo(0);
        assertThat(s.syncDown("5002", 8)).isEqualTo(0);
        assertThat(shardValues(s, "5002", 4)).containsExactly(2, 2, 2, 2);
        assertThat(s.syncDown("8888", 1)).isEqualTo(-1);
        assertThat(s.syncDown("5002", 0)).isEqualTo(1);
        assertThat(shardValues(s, "5002", 4)).containsExactly(0, 0, 0, 0);
    }

    @Test
    void syncDownUsesStoredShardCountNotConfigured() {
        shards(8).initialize("5003", 80, now() - 10, now() + 3600);
        SeckillStockShards four = shards(4);

        assertThat(four.syncDown("5003", 20)).isEqualTo(1);
        assertThat(total(four, "5003", 8)).isEqualTo(20);
    }

    // ---------- listing ----------

    @Test
    @SuppressWarnings("unchecked")
    void listingSumsShardsAndSkipsPreShardingSales() {
        SeckillStockShards s = shards(4);
        s.initialize("6001", 10, now() - 10, now() + 3600);
        shards(8).initialize("6002", 16, now() - 10, now() + 3600); // different stored count
        redis.opsForHash().putAll("seckill:activity:6003",
                Map.of("startTime", "1", "endTime", "2")); // pre-sharding, no shardCount
        buy(controller(s), "6001", 2, "u");

        ResponseEntity<?> response = controller(s).getSeckillProducts();
        Map<String, Object> body = (Map<String, Object>) response.getBody();
        List<Map<String, Object>> products = (List<Map<String, Object>>) body.get("products");
        Map<String, String> stockById = new HashMap<>();
        for (Map<String, Object> p : products) {
            stockById.put((String) p.get("productId"), (String) p.get("stock"));
        }

        assertThat(stockById).containsExactlyInAnyOrderEntriesOf(Map.of("6001", "8", "6002", "16"));
    }
}
