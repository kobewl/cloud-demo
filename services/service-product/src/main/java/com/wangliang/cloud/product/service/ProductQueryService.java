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

import java.util.*;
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

    public List<Product> listWithCache() {
        Optional<List<Long>> cachedIds = productInfoCache.getListIds();
        if (cachedIds.isPresent()) {
            return assembleProducts(cachedIds.get());
        }

        String lockKey = "cloud-demo:product:lock:list";
        RLock lock = redissonClient.getLock(lockKey);
        boolean locked = false;
        try {
            locked = lock.tryLock(2, TimeUnit.SECONDS);
            if (!locked) {
                throw new BusinessException(ResultCode.SYSTEM_ERROR);
            }
            cachedIds = productInfoCache.getListIds();
            if (cachedIds.isPresent()) {
                return assembleProducts(cachedIds.get());
            }

            List<Product> products = productService.list();
            List<Long> ids = new ArrayList<>();
            for (Product product : products) {
                ids.add(product.getId());
                productInfoCache.put(product);
            }
            productInfoCache.putListIds(ids);
            return products;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new BusinessException(ResultCode.SYSTEM_ERROR);
        } finally {
            if (locked && lock.isHeldByCurrentThread()) {
                lock.unlock();
            }
        }
    }

    private List<Product> assembleProducts(List<Long> ids) {
        if (ids == null || ids.isEmpty()) {
            return List.of();
        }

        Map<Long, ProductCacheLookup> lookups = productInfoCache.getMany(ids);
        Map<Long, Product> found = new HashMap<>();
        List<Long> missedIds = new ArrayList<>();
        List<Long> staleIds = new ArrayList<>();

        for (Long id : ids) {
            ProductCacheLookup lookup = lookups.get(id);
            if (lookup != null && lookup.isHit()) {
                found.put(id, lookup.getProduct());
            } else if (lookup != null && lookup.isEmpty()) {
                staleIds.add(id);
            } else {
                missedIds.add(id);
            }
        }

        if (!missedIds.isEmpty()) {
            Set<Long> dbFoundIds = new HashSet<>();
            for (Product product : productService.listByIds(missedIds)) {
                productInfoCache.put(product);
                found.put(product.getId(), product);
                dbFoundIds.add(product.getId());
            }
            for (Long id : missedIds) {
                if (!dbFoundIds.contains(id)) {
                    productInfoCache.putEmpty(id);
                    staleIds.add(id);
                }
            }
        }

        List<Product> result = new ArrayList<>();
        for (Long id : ids) {
            Product product = found.get(id);
            if (product != null) {
                result.add(product);
            }
        }
        if (!staleIds.isEmpty()) {
            removeStaleIdsFromList(staleIds);
        }
        return result;
    }

    private void removeStaleIdsFromList(List<Long> staleIds) {
        String lockKey = "cloud-demo:product:lock:list";
        RLock listLock = redissonClient.getLock(lockKey);
        boolean listLocked = false;
        try {
            listLocked = listLock.tryLock(2, TimeUnit.SECONDS);
            if (!listLocked) {
                return;
            }
            Optional<List<Long>> cachedIds = productInfoCache.getListIds();
            if (cachedIds.isEmpty()) {
                return;
            }
            List<Long> listIds = new ArrayList<>(cachedIds.get());
            if (listIds.removeAll(staleIds)) {
                productInfoCache.putListIds(listIds);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            if (listLocked && listLock.isHeldByCurrentThread()) {
                listLock.unlock();
            }
        }
    }
}
