package com.wangliang.cloud.product.cache;

import com.wangliang.cloud.product.entity.Product;

/**
 * 商品缓存的一次读取结果：必须区分「没查到 Key」和「查到了空值」。
 * 未命中才去查库；命中空值说明已经确认商品不存在，不要再打数据库。
 */
public final class ProductCacheLookup {

    public enum Status {
        /** Redis 里没有这个 Key */
        MISS,
        /** 缓存里是商品信息 */
        HIT,
        /** 缓存里是空值标记，商品不存在 */
        EMPTY
    }

    private final Status status;
    private final Product product;

    private ProductCacheLookup(Status status, Product product) {
        this.status = status;
        this.product = product;
    }

    public static ProductCacheLookup miss() {
        return new ProductCacheLookup(Status.MISS, null);
    }

    public static ProductCacheLookup hit(Product product) {
        return new ProductCacheLookup(Status.HIT, product);
    }

    public static ProductCacheLookup empty() {
        return new ProductCacheLookup(Status.EMPTY, null);
    }

    public boolean isMiss() {
        return status == Status.MISS;
    }

    public boolean isHit() {
        return status == Status.HIT;
    }

    public boolean isEmpty() {
        return status == Status.EMPTY;
    }

    public Product getProduct() {
        return product;
    }
}
