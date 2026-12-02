package com.wangliang.cloud.product.dto;

import lombok.Data;

import java.math.BigDecimal;

/**
 * 更新商品用的入参：只暴露允许改的字段，避免请求直接改到实体上的 id、createdAt。
 */
@Data
public class ProductUpdateDTO {

    /** 商品名称 */
    private String name;

    /** 价格 */
    private BigDecimal price;

    /** 描述 */
    private String description;
}
