package com.wangliang.cloud.product.service;

import com.wangliang.cloud.product.entity.Product;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class ProductCreateTx {

    private final ProductService productService;

    @Transactional(rollbackFor = Exception.class)
    public void create(Product product) {
        productService.save(product);
    }
}
