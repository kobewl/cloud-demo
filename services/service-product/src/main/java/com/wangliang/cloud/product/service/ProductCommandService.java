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
            // 提交后删掉旧的商品缓存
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
            // 提交后，再尝试删除缓存
            productInfoCache.evictOrThrow(productId);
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
}
