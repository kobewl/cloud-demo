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
 * 支付后退款的全局事务本体：先条件把已支付改为已退款，成功后再回补库存。
 * 单独做成 Bean，是因为 {@code @GlobalTransactional} 靠 Spring AOP 代理生效，
 * 同类里自调用会绕过代理（与 {@link OrderCreateTx}、{@link OrderPayTx}、{@link OrderCancelTx} 相同）。
 * <p>
 * 不能复用 {@link OrderCancelTx}：取消只关未支付订单，退款走的是已支付 → 已退款。
 */
@Component
@RequiredArgsConstructor
public class OrderRefundTx {

    private final OrderMapper orderMapper;

    private final StockFeignClient stockFeignClient;

    @GlobalTransactional(timeoutMills = 30000, name = "order-refund")
    @Transactional(rollbackFor = Exception.class)
    public void refund(Long orderId) {
        // 1. 校验 orderId
        if (orderId == null || orderId <= 0) {
            throw new BusinessException(ResultCode.PARAM_ERROR);
        }
        // 2. 锁行：orderMapper.selectByIdForUpdate(orderId)
        Order order = orderMapper.selectByIdForUpdate(orderId);
        // 3. 没有订单：ORDER_NOT_FOUND
        if (order == null) {
            throw new BusinessException(ResultCode.ORDER_NOT_FOUND);
        }
        // 4. 已经是 3：直接返回，不要再调库存
        if (order.getStatus() != null && order.getStatus() == 3) {
            return;
        }
        // 5. 不是已支付 1：PARAM_ERROR（已取消的 2 也不能走这里）
        if (order.getStatus() == null || order.getStatus() != 1) {
            throw new BusinessException(ResultCode.PARAM_ERROR);
        }
        // 6. refundIfPaid 把 1 改成 3，没改到就抛 PARAM_ERROR
        if (orderMapper.refundIfPaid(orderId) == 0) {
            throw new BusinessException(ResultCode.PARAM_ERROR);
        }
        // 7. 改到了才调 stockFeignClient.refundHold；返回码不是 0 就按返回码抛出，让全局事务回滚
        R<Void> refundR = stockFeignClient.refundHold(orderId);
        if (refundR.getCode() != 0) {
            throw new BusinessException(refundR.getCode(), refundR.getMsg());
        }
    }
}
