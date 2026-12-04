package com.wangliang.cloud.product.service;

import com.wangliang.cloud.common.core.api.ResultCode;
import com.wangliang.cloud.common.core.exception.BusinessException;
import com.wangliang.cloud.product.cache.ProductInfoCache;
import com.wangliang.cloud.product.dto.ProductUpdateDTO;
import com.wangliang.cloud.product.entity.Product;
import lombok.RequiredArgsConstructor;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

@Service
@RequiredArgsConstructor
public class ProductCommandService {

    private final ProductCreateTx productCreateTx;
    private final ProductUpdateTx productUpdateTx;
    private final ProductDeleteTx productDeleteTx;
    private final ProductInfoCache productInfoCache;
    private final RedissonClient redissonClient;

    public void create(Product product) {
        if (product == null) {
            throw new BusinessException(ResultCode.PARAM_ERROR);
        }

        Long productId = product.getId();
        RLock lock = null;
        boolean locked = false;
        try {
            // 请求里带了 ID：可能已经有人查过并写入了空值缓存，先锁再保存，避免和查询写空值撞车
            if (productId != null) {
                lock = redissonClient.getLock("cloud-demo:product:lock:" + productId);
                locked = lock.tryLock(2, TimeUnit.SECONDS);
                if (!locked) {
                    throw new BusinessException(ResultCode.SYSTEM_ERROR);
                }
            }

            // 当前调用链没有外层事务：返回后，新增事务已提交
            productCreateTx.create(product);

            // 保存后一定要有 ID（请求自带，或由雪花算法生成）
            productId = product.getId();
            if (productId == null) {
                throw new BusinessException(ResultCode.PRODUCT_SAVE_FAIL);
            }

            // 请求里没带 ID 时，保存后才知道 ID，这里再加同一把锁
            if (lock == null) {
                lock = redissonClient.getLock("cloud-demo:product:lock:" + productId);
                locked = lock.tryLock(2, TimeUnit.SECONDS);
                if (!locked) {
                    throw new BusinessException(ResultCode.SYSTEM_ERROR);
                }
            }

            productInfoCache.evictOrThrow(productId);
            addIdToListCache(productId);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new BusinessException(ResultCode.SYSTEM_ERROR);
        } finally {
            if (locked && lock != null && lock.isHeldByCurrentThread()) {
                lock.unlock();
            }
        }
    }

    public void update(Long productId, ProductUpdateDTO dto) {
        if (productId == null || dto == null) {
            throw new BusinessException(ResultCode.PARAM_ERROR);
        }

        String lockKey = "cloud-demo:product:lock:" + productId;
        RLock lock = redissonClient.getLock(lockKey);
        boolean locked = false;
        try {
            locked = lock.tryLock(2, TimeUnit.SECONDS);
            if (!locked) {
                throw new BusinessException(ResultCode.SYSTEM_ERROR);
            }
            // 当前调用链没有外层事务：返回后，更新事务已提交
            productUpdateTx.update(productId, dto);
            // 提交后只删这个商品的缓存，ID 列表不用动
            productInfoCache.evictOrThrow(productId);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new BusinessException(ResultCode.SYSTEM_ERROR);
        } finally {
            if (locked && lock.isHeldByCurrentThread()) {
                lock.unlock();
            }
        }
    }

    public void delete(Long productId) {

        String lockKey = "cloud-demo:product:lock:" + productId;
        RLock lock = redissonClient.getLock(lockKey);
        // 获取商品锁
        boolean locked = false;
        try {
            // 申请锁：最多等待 2 秒
            locked = lock.tryLock(2, TimeUnit.SECONDS);
            if (!locked) {
                throw new BusinessException(ResultCode.SYSTEM_ERROR);
            }
            // 当前调用链没有外层事务：返回后，删除事务已提交
            productDeleteTx.delete(productId);
            // 提交后删掉这个商品的缓存，并从 ID 列表里拿掉
            productInfoCache.evictOrThrow(productId);
            removeIdFromListCache(productId);
        }catch (InterruptedException e){
            Thread.currentThread().interrupt();
            throw new BusinessException(ResultCode.SYSTEM_ERROR);
        } finally {
            // 在这里释放商品锁
            if (locked && lock.isHeldByCurrentThread()) {
                lock.unlock();
            }

        }
    }

    /**
     * 新增成功后维护 ID 列表。商品锁之后再拿列表锁，避免和列表回填撞车。
     * 列表缓存不存在就不要新建，等下一次打开列表再回源；
     * 已经存在（包括空的 []）时，必须把新 ID 追加进去——[] 是命中，不是没有。
     */
    private void addIdToListCache(Long productId) {
        String lockKey = "cloud-demo:product:lock:list";
        RLock listLock = redissonClient.getLock(lockKey);
        boolean listLocked = false;
        try {
            listLocked = listLock.tryLock(2, TimeUnit.SECONDS);
            if (!listLocked) {
                throw new BusinessException(ResultCode.SYSTEM_ERROR);
            }
            Optional<List<Long>> cachedIds = productInfoCache.getListIds();
            if (cachedIds.isEmpty()) {
                productInfoCache.evictListOrThrow();
                return;
            }
            List<Long> ids = new ArrayList<>(cachedIds.get());
            if (ids.contains(productId)) {
                return;
            }
            ids.add(productId);
            try {
                productInfoCache.putListIdsOrThrow(ids);
            } catch (RuntimeException e) {
                productInfoCache.evictListOrThrow();
                throw e;
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new BusinessException(ResultCode.SYSTEM_ERROR);
        } finally {
            if (listLocked && listLock.isHeldByCurrentThread()) {
                listLock.unlock();
            }
        }
    }

    /**
     * 删除成功后维护 ID 列表。列表缓存已存在时，把这个 ID 拿掉再写回（拿掉后是空列表就写 []）。
     * 列表缓存不存在就不用管。单个商品缓存的删除在调用方已经做了。
     */
    private void removeIdFromListCache(Long productId) {
        String lockKey = "cloud-demo:product:lock:list";
        RLock listLock = redissonClient.getLock(lockKey);
        boolean listLocked = false;
        try {
            listLocked = listLock.tryLock(2, TimeUnit.SECONDS);
            if (!listLocked) {
                throw new BusinessException(ResultCode.SYSTEM_ERROR);
            }
            Optional<List<Long>> cachedIds = productInfoCache.getListIds();
            if (cachedIds.isEmpty()) {
                productInfoCache.evictListOrThrow();
                return;
            }
            List<Long> ids = new ArrayList<>(cachedIds.get());
            if (!ids.remove(productId)) {
                return;
            }
            try {
                productInfoCache.putListIdsOrThrow(ids);
            } catch (RuntimeException e) {
                productInfoCache.evictListOrThrow();
                throw e;
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new BusinessException(ResultCode.SYSTEM_ERROR);
        } finally {
            if (listLocked && listLock.isHeldByCurrentThread()) {
                listLock.unlock();
            }
        }
    }
}
