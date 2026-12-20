package com.cinema.moviesearch.service;

import com.cinema.moviesearch.config.CacheProperties;
import com.cinema.moviesearch.exception.ServiceOverloadedException;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JavaType;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.resilience4j.bulkhead.Bulkhead;
import io.github.resilience4j.bulkhead.BulkheadFullException;
import io.github.resilience4j.bulkhead.BulkheadRegistry;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Component;

/**
 * Cache-aside with three production concerns handled explicitly:
 *
 * <ol>
 *   <li><b>Redis is optional.</b> Every Redis call is guarded by the {@code redis} circuit breaker and a short
 *       command timeout. When Redis is unhealthy we skip it and read from PostgreSQL. Redis never decides
 *       booking correctness; it only serves catalog reads.</li>
 *   <li><b>Overload protection on fallback.</b> All origin loads (DB or downstream service) go through the {@code cacheLoader} bulkhead.
 *       If Redis dies under peak load, excess requests get a fast 503 (load shedding) instead of
 *       exhausting the connection pool.</li>
 *   <li><b>Stampede protection.</b> On a miss, one caller per key wins a short Redis lock
 *       ({@code SET NX PX}) and loads; the others briefly poll for the value. TTLs are jittered so hot keys
 *       don't expire together.</li>
 * </ol>
 */
@Component
public class CacheAside {

    private static final Logger log = LoggerFactory.getLogger(CacheAside.class);
    /** Compare-and-delete so we never release a lock another caller acquired after ours expired. */
    private static final RedisScript<Long> RELEASE_LOCK = new DefaultRedisScript<>(
            "if redis.call('get', KEYS[1]) == ARGV[1] then return redis.call('del', KEYS[1]) else return 0 end",
            Long.class);

    private final StringRedisTemplate redis;
    private final ObjectMapper objectMapper;
    private final CacheProperties props;
    private final CircuitBreaker redisBreaker;
    private final Bulkhead dbBulkhead;
    private final Counter hits;
    private final Counter misses;
    private final Counter errors;

    public CacheAside(StringRedisTemplate redis, ObjectMapper objectMapper, CacheProperties props,
                      CircuitBreakerRegistry breakers, BulkheadRegistry bulkheads, MeterRegistry meters) {
        this.redis = redis;
        this.objectMapper = objectMapper;
        this.props = props;
        this.redisBreaker = breakers.circuitBreaker("redis");
        this.dbBulkhead = bulkheads.bulkhead("cacheLoader");
        this.hits = Counter.builder("catalog.cache.requests").tag("result", "hit").register(meters);
        this.misses = Counter.builder("catalog.cache.requests").tag("result", "miss").register(meters);
        this.errors = Counter.builder("catalog.cache.requests").tag("result", "error").register(meters);
    }

    public <T> T get(String key, Duration ttl, JavaType type, Supplier<T> loader) {
        Optional<T> cached = read(key, type);
        if (cached.isPresent()) {
            hits.increment();
            return cached.get();
        }
        misses.increment();

        String lockKey = "lock:" + key;
        String token = UUID.randomUUID().toString();
        boolean lockHeld = tryLock(lockKey, token);
        try {
            if (!lockHeld && redisBreaker.getState() == CircuitBreaker.State.CLOSED) {
                // Another caller is loading this key: wait briefly for it instead of stampeding the DB.
                Optional<T> loadedByOther = awaitValue(key, type);
                if (loadedByOther.isPresent()) {
                    return loadedByOther.get();
                }
            }
            T value = loadFromDatabase(loader);
            write(key, value, ttl);
            return value;
        } finally {
            if (lockHeld) {
                releaseLock(lockKey, token);
            }
        }
    }

    /** Reads a value without loading. Used for stale-while-unavailable fallbacks. */
    public <T> Optional<T> peek(String key, JavaType type) {
        return read(key, type);
    }

    public void put(String key, Object value, Duration ttl) {
        write(key, value, ttl);
    }

    public void evict(String key) {
        guarded(() -> redis.delete(key));
    }

    /** Generational invalidation: bumping the generation orphans all keys of a namespace (they expire by TTL). */
    public long generation(String namespace) {
        String value = guarded(() -> redis.opsForValue().get("gen:" + namespace));
        return value == null ? 0 : Long.parseLong(value);
    }

    public void bumpGeneration(String namespace) {
        guarded(() -> redis.opsForValue().increment("gen:" + namespace));
    }

    public JavaType type(Class<?> raw) {
        return objectMapper.constructType(raw);
    }

    public JavaType listOf(Class<?> element) {
        return objectMapper.getTypeFactory().constructCollectionType(List.class, element);
    }

    public JavaType parametric(Class<?> raw, Class<?>... params) {
        return objectMapper.getTypeFactory().constructParametricType(raw, params);
    }

    private <T> T loadFromDatabase(Supplier<T> loader) {
        try {
            return Bulkhead.decorateSupplier(dbBulkhead, loader).get();
        } catch (BulkheadFullException e) {
            throw new ServiceOverloadedException("Catalog database fallback saturated; shedding load", e);
        }
    }

    private <T> Optional<T> read(String key, JavaType type) {
        String json = guarded(() -> redis.opsForValue().get(key));
        if (json == null) {
            return Optional.empty();
        }
        try {
            return Optional.of(objectMapper.readValue(json, type));
        } catch (JsonProcessingException e) {
            log.warn("Discarding undeserializable cache entry key={}", key);
            evict(key);
            return Optional.empty();
        }
    }

    private void write(String key, Object value, Duration ttl) {
        String json;
        try {
            json = objectMapper.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Cannot serialize cache value for " + key, e);
        }
        long ttlMs = jittered(ttl).toMillis();
        guarded(() -> {
            redis.opsForValue().set(key, json, ttlMs, TimeUnit.MILLISECONDS);
            return null;
        });
    }

    private boolean tryLock(String lockKey, String token) {
        Boolean acquired = guarded(() -> redis.opsForValue()
                .setIfAbsent(lockKey, token, props.lockTtl().toMillis(), TimeUnit.MILLISECONDS));
        // If Redis is unavailable we "hold" nothing and simply load; the DB bulkhead bounds the damage.
        return Boolean.TRUE.equals(acquired);
    }

    private void releaseLock(String lockKey, String token) {
        guarded(() -> redis.execute(RELEASE_LOCK, List.of(lockKey), token));
    }

    private <T> Optional<T> awaitValue(String key, JavaType type) {
        long deadline = System.nanoTime() + props.lockWaitMax().toNanos();
        while (System.nanoTime() < deadline) {
            try {
                Thread.sleep(props.lockPollInterval().toMillis());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return Optional.empty();
            }
            Optional<T> value = read(key, type);
            if (value.isPresent()) {
                return value;
            }
        }
        return Optional.empty();
    }

    private Duration jittered(Duration ttl) {
        double factor = 1 + ThreadLocalRandom.current().nextDouble(-props.ttlJitter(), props.ttlJitter());
        return Duration.ofMillis(Math.max(1, (long) (ttl.toMillis() * factor)));
    }

    /**
     * Executes a Redis operation through the circuit breaker. Any Redis failure degrades to "cache miss"
     * (null) rather than failing the request.
     */
    private <T> T guarded(Supplier<T> operation) {
        if (!redisBreaker.tryAcquirePermission()) {
            return null;
        }
        long start = System.nanoTime();
        try {
            T result = operation.get();
            redisBreaker.onSuccess(System.nanoTime() - start, TimeUnit.NANOSECONDS);
            return result;
        } catch (RuntimeException e) {
            redisBreaker.onError(System.nanoTime() - start, TimeUnit.NANOSECONDS, e);
            errors.increment();
            log.debug("Redis unavailable, degrading to database: {}", e.toString());
            return null;
        }
    }
}
