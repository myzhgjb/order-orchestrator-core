package com.myzhgjb.orderflow.domain;

import com.myzhgjb.orderflow.statemachine.OrderState;

import java.time.Instant;

import java.util.LinkedHashMap;

import java.util.Map;

/**
 * 订单聚合根。
 *
 * <p>字段全部是基础类型，目的是让检查点快照可以直接 JSON 序列化/反序列化，
 * 恢复时不需要额外的 Codec 层（对比参考实现的 InquiryCodec，这里更简单，
 * 但同样的语义：快照必须能 1:1 还原业务上下文）。</p>
 */
public class Order {

    public String id;
    public String orderNo;
    public String runId;
    public String channel;
    public String customer;
    public String skuCode;
    public String skuName;
    public int qty;
    /** 下单金额（分），避免浮点误差 */
    public long amountCents;
    /** 实付金额（分） */
    public long paidCents;
    public String state = "CREATED";
    public String warehouse = "WH-SH-01";
    public String paymentNo;
    public String waybillNo;
    public String carrier = "顺丰";
    public boolean validated;
    public boolean stockReserved;
    /** 补偿时是否已回滚释放过库存 */
    public boolean stockReleased;
    public boolean picked;
    public boolean anomalous;
    public String anomalyReason;
    public int shipAttempts;
    public int compensationCount;
    public long createdAtMillis;
    public String createdAt;
    public String updatedAt;
    /** 最近一条检查点序号，用于界面显示"打到第几帧" */
    public int cpSeq;

    public Order() {
    }

    public static Order create(String orderNo, String channel, String customer,
                               String skuCode, String skuName, int qty, long amountCents) {
        Order o = new Order();
        o.id = orderNo;
        o.orderNo = orderNo;
        o.runId = "RUN-" + orderNo;
        o.channel = channel;
        o.customer = customer;
        o.skuCode = skuCode;
        o.skuName = skuName;
        o.qty = qty;
        o.amountCents = amountCents;
        o.state = "CREATED";
        o.createdAtMillis = System.currentTimeMillis();
        o.createdAt = Instant.now().toString();
        o.updatedAt = o.createdAt;
        return o;
    }

    public OrderState state() {
        return OrderState.valueOf(state);
    }

    public void setState(OrderState next) {
        this.state = next.name();
        this.updatedAt = Instant.now().toString();
    }

    public void touch() {
        this.updatedAt = Instant.now().toString();
    }

    /** 距离下单已经过去的毫秒数 */
    public long ageMs() {
        return System.currentTimeMillis() - createdAtMillis;
    }

    public static String yuan(long cents) {
        return String.format("%.2f", cents / 100.0);
    }

    public Map<String, Object> toView() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", id);
        m.put("orderNo", orderNo);
        m.put("runId", runId);
        m.put("channel", channel);
        m.put("customer", customer);
        m.put("skuCode", skuCode);
        m.put("skuName", skuName);
        m.put("qty", qty);
        m.put("amountCents", amountCents);
        m.put("amountYuan", yuan(amountCents));
        m.put("paidYuan", yuan(paidCents));
        m.put("state", state);
        m.put("warehouse", warehouse);
        m.put("paymentNo", paymentNo);
        m.put("waybillNo", waybillNo);
        m.put("carrier", carrier);
        m.put("validated", validated);
        m.put("stockReserved", stockReserved);
        m.put("stockReleased", stockReleased);
        m.put("picked", picked);
        m.put("anomalous", anomalous);
        m.put("anomalyReason", anomalyReason);
        m.put("shipAttempts", shipAttempts);
        m.put("compensationCount", compensationCount);
        m.put("ageSeconds", ageMs() / 1000);
        m.put("createdAt", createdAt);
        m.put("updatedAt", updatedAt);
        m.put("cpSeq", cpSeq);
        return m;
    }
}
