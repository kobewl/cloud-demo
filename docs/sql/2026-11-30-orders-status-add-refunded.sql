-- 已有 order_db.orders 补充状态注释：3-已退款（列类型和默认值不变，只需执行一次）
-- 执行库：order_db
-- 这只改注释，不加列；未执行也不影响退款功能，只是库里的字段说明还停在 0/1/2
USE order_db;

ALTER TABLE orders
    MODIFY COLUMN status TINYINT NOT NULL DEFAULT 0 COMMENT '状态：0-已创建 1-已支付 2-已取消 3-已退款';
