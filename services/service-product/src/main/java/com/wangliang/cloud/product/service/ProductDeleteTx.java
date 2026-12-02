package com.wangliang.cloud.product.service;

import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class ProductDeleteTx {

    private final ProductService productService;

    @Transactional(rollbackFor = Exception.class)
    public void delete(Long productId) {
        productService.removeById(productId);
    }
}
