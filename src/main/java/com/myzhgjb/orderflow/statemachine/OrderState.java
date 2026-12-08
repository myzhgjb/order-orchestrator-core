package com.myzhgjb.orderflow.statemachine;

import java.util.EnumMap;
import java.util.EnumSet;
import java.util.Map;
import java.util.Set;

/**
 * 订单状态机。
 *
 * <p>下单链路涉及库存、支付、物流三个外部系统，任何一个环节失败都会让订单停在
 * "说不清"的中间态。所以这里把状态与合法流转写成显式白名单：</p>
 * <ul>
 *   <li>任何跳步（例如 CREATED 直接 SHIPPED）都会被 {@link #requireTransitionTo} 拒绝；</li>
 *   <li>崩溃恢复时可以从状态直接推断下一步该做什么，不靠 if-else 猜；</li>
 *   <li>测试里可以穷举非法流转，防止后续改代码把链路搞乱。</li>
 * </ul>
 */
public enum OrderState {

    /** 已创建，待风控校验 */
    CREATED,
    /** 已锁定库存，等待支付 */
    RESERVED,
    /** 已支付，等待拣货发货 */
    PAID,
    /** 已发货，物流在途 */
    SHIPPED,
    /** 买家已签收 */
    DELIVERED,
    /** 已结算关单 */
    CLOSED,
    /** 已取消（含超时未支付自动释放库存） */
    CANCELLED;

    private static final Map<OrderState, Set<OrderState>> ALLOWED = new EnumMap<>(OrderState.class);

    static {
        ALLOWED.put(CREATED, EnumSet.of(RESERVED, CANCELLED));
        ALLOWED.put(RESERVED, EnumSet.of(PAID, CANCELLED));
        ALLOWED.put(PAID, EnumSet.of(SHIPPED, CANCELLED));
        ALLOWED.put(SHIPPED, EnumSet.of(DELIVERED));
        ALLOWED.put(DELIVERED, EnumSet.of(CLOSED));
        ALLOWED.put(CLOSED, EnumSet.noneOf(OrderState.class));
        ALLOWED.put(CANCELLED, EnumSet.noneOf(OrderState.class));
    }

    public boolean canTransitionTo(OrderState next) {
        return ALLOWED.getOrDefault(this, Set.of()).contains(next);
    }

    public Set<OrderState> allowedNext() {
        return ALLOWED.getOrDefault(this, Set.of());
    }

    public boolean isTerminal() {
        return this == CLOSED || this == CANCELLED;
    }

    /** 校验并返回下一个状态。非法流转直接抛异常，绝不静默放过。 */
    public OrderState requireTransitionTo(OrderState next) {
        if (!canTransitionTo(next)) {
            throw new IllegalStateException(
                    "非法状态流转: " + this + " -> " + next + "，允许的下一个状态: " + allowedNext());
        }
        return next;
    }

    /** 是否已经付过款（用于超时扫描判断"无需释放库存"） */
    public boolean isPaidOrLater() {
        return this == PAID || this == SHIPPED || this == DELIVERED || this == CLOSED;
    }
}
