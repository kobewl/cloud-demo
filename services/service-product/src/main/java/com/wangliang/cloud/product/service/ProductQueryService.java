package com.wangliang.cloud.product.service;

import com.wangliang.cloud.common.core.api.ResultCode;
import com.wangliang.cloud.common.core.exception.BusinessException;
import com.wangliang.cloud.product.cache.ProductCacheLookup;
import com.wangliang.cloud.product.cache.ProductInfoCache;
import com.wangliang.cloud.product.entity.Product;
import lombok.RequiredArgsConstructor;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.springframework.stereotype.Service;

import java.util.concurrent.TimeUnit;

@Service
@RequiredArgsConstructor
public class ProductQueryService {

    private final ProductInfoCache productInfoCache;
    private final ProductService productService;
    private final RedissonClient redissonClient;

    public Product getByIdWithCache(Long productId) {
        // 1. 先读缓存，命中商品或命中空值都直接返回，不加锁
        ProductCacheLookup lookup = productInfoCache.get(productId);
        if (lookup.isHit()) {
            return lookup.getProduct();
        }
        if (lookup.isEmpty()) {
            throw new BusinessException(ResultCode.PRODUCT_NOT_FOUND);
        }

        // 2. 查询和删除共用这把锁，避免同时操作同一个商品
        String lockKey = "cloud-demo:product:lock:" + productId;
        RLock lock = redissonClient.getLock(lockKey);
        boolean locked = false;

        try {
            locked = lock.tryLock(2, TimeUnit.SECONDS);
            if (!locked) {
                throw new BusinessException(ResultCode.SYSTEM_ERROR);
            }
            // 3. 等锁期间，其他请求可能已经回填了商品或空值，再查一次
            lookup = productInfoCache.get(productId);
            if (lookup.isHit()) {
                return lookup.getProduct();
            }
            if (lookup.isEmpty()) {
                throw new BusinessException(ResultCode.PRODUCT_NOT_FOUND);
            }

            // 4. 查库和回填，都在持锁期间完成
            Product product = productService.getById(productId);
            if (product == null) {
                productInfoCache.putEmpty(productId);
                throw new BusinessException(ResultCode.PRODUCT_NOT_FOUND);
            }
            productInfoCache.put(product);
            return product;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new BusinessException(ResultCode.SYSTEM_ERROR);
        } finally {
            if (locked && lock.isHeldByCurrentThread()) {
                lock.unlock();
            }
        }
    }
}
