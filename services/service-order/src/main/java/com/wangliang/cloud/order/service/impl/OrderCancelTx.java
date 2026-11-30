package com.wangliang.cloud.order.service.impl;

import com.wangliang.cloud.common.core.api.R;
import com.wangliang.cloud.common.core.api.ResultCode;
import com.wangliang.cloud.common.core.exception.BusinessException;
import com.wangliang.cloud.order.entity.Order;
import com.wangliang.cloud.order.feign.StockFeignClient;
import com.wangliang.cloud.order.mapper.OrderMapper;
import lombok.RequiredArgsConstructor;
import org.apache.seata.spring.annotation.GlobalTransactional;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/**
 * 用户取消未支付订单的全局事务本体：先条件关闭待支付订单，成功后再释放预占。
 * 单独做成 Bean，是因为 {@code @GlobalTransactional} 靠 Spring AOP 代理生效，
 * 同类里自调用会绕过代理（与 {@link OrderCreateTx}、{@link OrderTimeoutTx}、{@link OrderPayTx} 相同）。
 */
@Component
@RequiredArgsConstructor
public class OrderCancelTx {

    private final OrderMapper orderMapper;

    private final StockFeignClient stockFeignClient;

    @GlobalTransactional(timeoutMills = 30000, name = "order-cancel")
    @Transactional(rollbackFor = Exception.class)
    public void cancel(Long orderId) {
        if (orderId == null){
            throw new BusinessException(ResultCode.PARAM_ERROR);
        }
        Order order = orderMapper.selectByIdForUpdate(orderId);
        if (order == null) {
            throw new BusinessException(ResultCode.ORDER_NOT_FOUND);
        }
        if (order.getStatus() != null && order.getStatus() == 2) {
            return;
        }
        if (order.getStatus() == null || order.getStatus() != 0) {
            throw new BusinessException(ResultCode.PARAM_ERROR);
        }
        if (orderMapper.closeIfPending(orderId) == 0) {
            throw new BusinessException(ResultCode.PARAM_ERROR);
        }
        R<Void> releaseR = stockFeignClient.releaseHold(orderId);
        if (releaseR.getCode() != 0) {
            throw new BusinessException(releaseR.getCode(), releaseR.getMsg());
        }

    }
}
