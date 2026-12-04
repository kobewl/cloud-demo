package com.wangliang.cloud.product.cache;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.wangliang.cloud.product.config.ProductCacheProperties;
import com.wangliang.cloud.product.entity.Product;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.stereotype.Component;

import java.util.*;
import java.util.concurrent.TimeUnit;

/**
 * 商品基础信息缓存（Cache Aside 的读 / 写 / 失效三个动作都收在这里）。
 *
 * <p><b>只缓存商品信息，不缓存库存</b>（面试考点："库存这种高频变化的数据该不该缓存"）：
 * 库存每下一单就变，且扣减发生在 service-stock / service-order，商品服务感知不到，
 * 缓存进来必然出现"下单后详情页库存不变"的脏读。所以动静分离：
 * 名称、价格这类低频变化的数据进缓存；库存每次实时查（秒杀场景再单独用 Redis 预扣库存方案）。</p>
 *
 * <p><b>为什么用 StringRedisTemplate + 显式指定类型反序列化</b>：
 * 之前用 GenericJackson2JsonRedisSerializer(objectMapper) 传入了 Spring 的 ObjectMapper，
 * 这个构造器不会写入 @class 类型信息，读回来是 LinkedHashMap，
 * {@code instanceof} 判断永远为 false —— 缓存只写不中。
 * 读的时候明确告诉 Jackson 目标类型，既不依赖 @class，也避开了"多态反序列化"的安全隐患。</p>
 *
 * <p><b>Redis 故障不影响主流程</b>：所有 Redis 异常只记日志，读失败当未命中（回源 DB），
 * 写/删失败靠 TTL 兜底过期。</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class ProductInfoCache {

    /**
     * 商品不存在时写入 Redis 的标记，不要反序列化成 Product。
     */
    public static final String EMPTY_VALUE = "null";

    private final StringRedisTemplate redisTemplate;
    private final ObjectMapper objectMapper;
    private final ProductCacheKeys keys;
    private final ProductCacheProperties properties;

    /**
     * 读缓存。
     *
     * @return 未命中 / 命中商品 / 命中空值；缓存关闭、Redis 异常、数据损坏都当成未命中（调用方回源 DB）
     */
    public ProductCacheLookup get(Long productId) {
        if (!properties.isEnabled()) {
            return ProductCacheLookup.miss();
        }
        String key = keys.info(productId);
        try {
            String json = redisTemplate.opsForValue().get(key);
            if (json == null) {
                return ProductCacheLookup.miss();
            }
            if (EMPTY_VALUE.equals(json)) {
                return ProductCacheLookup.empty();
            }
            return ProductCacheLookup.hit(objectMapper.readValue(json, Product.class));
        } catch (JsonProcessingException e) {
            // 数据格式不对（比如改了实体结构后的旧数据）：删掉坏数据，回源
            log.warn("商品缓存数据损坏，删除后回源，cacheKey={}", key, e);
            evict(productId);
            return ProductCacheLookup.miss();
        } catch (RuntimeException e) {
            log.warn("读取商品缓存失败，回源 DB，cacheKey={}", key, e);
            return ProductCacheLookup.miss();
        }
    }

    /**
     * 回填缓存（查 DB 之后调用）。
     */
    public void put(Product product) {
        if (!properties.isEnabled() || product == null || product.getId() == null) {
            return;
        }
        String key = keys.info(product.getId());
        try {
            String json = objectMapper.writeValueAsString(product);
            redisTemplate.opsForValue().set(key, json, properties.getDetailTtl());
        } catch (JsonProcessingException | RuntimeException e) {
            log.warn("写入商品缓存失败，cacheKey={}", key, e);
        }
    }

    /**
     * 写入「商品不存在」的空值标记（查库确认没有之后调用）。
     * 过期时间用 emptyTtl，不要用商品信息的 detailTtl。
     */
    public void putEmpty(Long productId) {
        if (!properties.isEnabled() || productId == null) {
            return;
        }
        String key = keys.info(productId);
        try {
            redisTemplate.opsForValue().set(key, EMPTY_VALUE, properties.getEmptyTtl());
        } catch (RuntimeException e) {
            log.warn("写入商品空值缓存失败，cacheKey={}", key, e);
        }
    }

    /**
     * 失效缓存（改/删 DB 之后调用：先更新数据库，再删缓存）。
     */
    public void evict(Long productId) {
        if (!properties.isEnabled()) {
            return;
        }
        String key = keys.info(productId);
        try {
            redisTemplate.delete(key);
        } catch (RuntimeException e) {
            log.warn("删除商品缓存失败，等待 TTL 过期，cacheKey={}", key, e);
        }
    }

    public void evictOrThrow(Long productId) {
        if (!properties.isEnabled()) {
            return;
        }

        String key = keys.info(productId);
        int maxAttempts = 3;

        for (int attempt = 1; attempt <= maxAttempts; attempt++) {
            try {
                redisTemplate.delete(key);
                return;
            } catch (RedisConnectionFailureException | QueryTimeoutException e) {
                log.warn("删除商品缓存失败，attempt={}/{}, cacheKey={}", attempt, maxAttempts, key, e);

                if (attempt == maxAttempts) {
                    throw new CacheEvictException("删除商品缓存失败, cacheKey=" + key, e);
                }

                try {
                    TimeUnit.MILLISECONDS.sleep(50L * attempt);
                } catch (InterruptedException interruptedException) {
                    Thread.currentThread().interrupt();
                    throw new CacheEvictException("等待重试时被中断，cacheKey=" + key, interruptedException);
                }
            }
        }
    }

    /**
     * 读列表 ID 缓存。
     *
     * @return 命中返回 ID 列表（空列表 [] 也算命中）；未命中、缓存关闭、异常、损坏返回 empty（调用方回源 DB）
     */
    public Optional<List<Long>> getListIds() {
        if (!properties.isEnabled()) {
            return Optional.empty();
        }
        String key = keys.list();
        try {
            String json = redisTemplate.opsForValue().get(key);
            if (json == null) {
                return Optional.empty();
            }
            List<Long> ids = objectMapper.readValue(json, new TypeReference<List<Long>>() {
            });
            return Optional.of(ids);
        } catch (JsonProcessingException e) {
            log.warn("列表 ID 缓存数据损坏，删除后回源，cacheKey={}", key, e);
            evictList();
            return Optional.empty();
        } catch (RuntimeException e) {
            log.warn("读取列表 ID 缓存失败，回源 DB，cacheKey={}", key, e);
            return Optional.empty();
        }
    }

    /**
     * 回填列表 ID 缓存。空列表也要写入，过期时间用 listTtl，不要用 emptyTtl。
     */
    public void putListIds(List<Long> ids) {
        if (!properties.isEnabled() || ids == null) {
            return;
        }
        String key = keys.list();
        try {
            String json = objectMapper.writeValueAsString(ids);
            redisTemplate.opsForValue().set(key, json, properties.getListTtl());
        } catch (JsonProcessingException | RuntimeException e) {
            log.warn("写入列表 ID 缓存失败，cacheKey={}", key, e);
        }
    }

    /**
     * 写入列表 ID 缓存，失败重试后先 evictListOrThrow，再抛 CacheEvictException。
     * 空列表也要写入。写路径用这个，不要用会吞掉失败的 putListIds。
     */
    public void putListIdsOrThrow(List<Long> ids) {
        if (!properties.isEnabled() || ids == null) {
            return;
        }

        String key = keys.list();
        int maxAttempts = 3;
        for (int attempt = 1; attempt <= maxAttempts; attempt++) {
            try {
                String json = objectMapper.writeValueAsString(ids);
                redisTemplate.opsForValue().set(key, json, properties.getListTtl());
                return;
            } catch (JsonProcessingException e) {
                log.warn("写入列表 ID 缓存失败，cacheKey={}", key, e);
                evictListOrThrow();
                throw new CacheEvictException("写入列表 ID 缓存失败, cacheKey=" + key, e);
            } catch (RedisConnectionFailureException | QueryTimeoutException e) {
                log.warn("写入列表 ID 缓存失败，attempt={}/{}, cacheKey={}", attempt, maxAttempts, key, e);
                if (attempt == maxAttempts) {
                    evictListOrThrow();
                    throw new CacheEvictException("写入列表 ID 缓存失败, cacheKey=" + key, e);
                }
                try {
                    TimeUnit.MILLISECONDS.sleep(50L * attempt);
                } catch (InterruptedException interruptedException) {
                    Thread.currentThread().interrupt();
                    evictListOrThrow();
                    throw new CacheEvictException("写入列表 ID 缓存失败, cacheKey=" + key, interruptedException);
                }
            }
        }
    }

    /**
     * 失效列表 ID 缓存，失败只打日志、等 TTL。
     */
    public void evictList() {
        if (!properties.isEnabled()) {
            return;
        }
        String key = keys.list();
        try {
            redisTemplate.delete(key);
        } catch (RuntimeException e) {
            log.warn("删除列表 ID 缓存失败，等待 TTL 过期，cacheKey={}", key, e);
        }

    }

    /**
     * 删除列表 ID 缓存，失败重试后抛 CacheEvictException。写法可参考 evictOrThrow。
     */
    public void evictListOrThrow() {
        if (!properties.isEnabled()) {
            return;
        }

        String key = keys.list();
        int maxAttempts = 3;

        for (int attempt = 1; attempt <= maxAttempts; attempt++) {
            try {
                redisTemplate.delete(key);
                return;
            } catch (RedisConnectionFailureException | QueryTimeoutException e) {
                log.warn("删除列表 ID 缓存失败，attempt={}/{}, cacheKey={}", attempt, maxAttempts, key, e);

                if (attempt == maxAttempts) {
                    throw new CacheEvictException("删除列表 ID 缓存失败, cacheKey=" + key, e);
                }

                try {
                    TimeUnit.MILLISECONDS.sleep(50L * attempt);
                } catch (InterruptedException interruptedException) {
                    Thread.currentThread().interrupt();
                    throw new CacheEvictException("等待重试时被中断，cacheKey=" + key, interruptedException);
                }
            }
        }
    }

    /**
     * 按一批 ID 读单个商品缓存，用一次 multiGet，不要循环调用 get。
     * 返回的 Map 请按传入 ID 的顺序对齐；每个 ID 用 ProductCacheLookup 表示未命中 / 命中商品 / 命中空值。
     */
    public Map<Long, ProductCacheLookup> getMany(List<Long> productIds) {
        if (productIds == null || productIds.isEmpty()) {
            return Map.of();
        }
        if (!properties.isEnabled()) {
            Map<Long, ProductCacheLookup> result = new LinkedHashMap<>();
            for (Long id : productIds) {
                result.put(id, ProductCacheLookup.miss());
            }
            return result;
        }

        List<String> keyList = new ArrayList<>();
        for (Long id : productIds) {
            keyList.add(keys.info(id));
        }
        try {
            List<String> values = redisTemplate.opsForValue().multiGet(keyList);
            Map<Long, ProductCacheLookup> result = new LinkedHashMap<>();
            for (int i = 0; i < productIds.size(); i++) {
                Long id = productIds.get(i);
                String json = values == null ? null : values.get(i);
                if (json == null) {
                    result.put(id, ProductCacheLookup.miss());
                } else if (EMPTY_VALUE.equals(json)) {
                    result.put(id, ProductCacheLookup.empty());
                } else {
                    try {
                        Product product = objectMapper.readValue(json, Product.class);
                        result.put(id, ProductCacheLookup.hit(product));
                    } catch (JsonProcessingException e) {
                        log.warn("商品缓存数据损坏，删除后回源，cacheKey={}", keys.info(id), e);
                        evict(id);
                        result.put(id, ProductCacheLookup.miss());
                    }
                }
            }
            return result;
        } catch (RuntimeException e) {
            log.warn("批量读取商品缓存失败，回源 DB", e);
            Map<Long, ProductCacheLookup> result = new LinkedHashMap<>();
            for (Long id : productIds) {
                result.put(id, ProductCacheLookup.miss());
            }
            return result;
        }
    }
}
