package com.wangliang.cloud.product.service;

import com.wangliang.cloud.common.core.api.ResultCode;
import com.wangliang.cloud.common.core.exception.BusinessException;
import com.wangliang.cloud.product.dto.ProductUpdateDTO;
import com.wangliang.cloud.product.entity.Product;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class ProductUpdateTx {

    private final ProductService productService;

    @Transactional(rollbackFor = Exception.class)
    public void update(Long productId, ProductUpdateDTO dto) {
        Product product = productService.getById(productId);
        if (product == null) {
            throw new BusinessException(ResultCode.PRODUCT_NOT_FOUND);
        }
        product.setName(dto.getName());
        product.setPrice(dto.getPrice());
        product.setDescription(dto.getDescription());
        if (!productService.updateById(product)) {
            throw new BusinessException(ResultCode.PRODUCT_UPDATE_FAIL);
        }
    }
}
