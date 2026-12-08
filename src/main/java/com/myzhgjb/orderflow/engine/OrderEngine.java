package com.myzhgjb.orderflow.engine;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.myzhgjb.orderflow.approval.ApprovalItem;
import com.myzhgjb.orderflow.approval.ApprovalQueue;
import com.myzhgjb.orderflow.audit.AuditService;
import com.myzhgjb.orderflow.checkpoint.Checkpoint;
import com.myzhgjb.orderflow.checkpoint.CheckpointStore;
import com.myzhgjb.orderflow.domain.Order;
import com.myzhgjb.orderflow.idempotency.IdempotencyService;
import com.myzhgjb.orderflow.statemachine.OrderState;
import jakarta.annotation.PostConstruct;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 订单编排引擎：8 步链路，每步都「做业务 → 落状态 → 写检查点」。
 *
 * <pre>
 * create → validate → reserve → pay → pick → ship → transit → deliver → close
 *          (风控)      (锁库)    (支付)  (拣货)  (出库)   (在途)    (签收)   (关单)
 * </pre>
 *
 * <p>三个容易出事的点，本类的处理方式：</p>
 * <ul>
 *   <li><b>只发一次货</b>：发货走幂等账本，幂等键 = 订单号 + 批次号，重复调用返回同一运单；</li>
 *   <li><b>超时释放库存</b>：定时扫描未支付订单，超过阈值自动取消并归还库存；</li>
 *   <li><b>异常补偿</b>：发货失败回滚预留库存，大额订单的补偿动作转人工审批。</li>
 * </ul>
 */
@Service
public class OrderEngine {

    /** 8 步主链路的步骤名，前端横向流程条按这个顺序渲染 */
    public static final List<String> FLOW_STEPS = List.of(
            "create", "validate", "reserve", "pay", "pick", "ship", "transit", "deliver");

    private final Map<String, Order> orders = new ConcurrentHashMap<>();
    private final CheckpointStore checkpointStore;
    private final IdempotencyService idempotency;
    private final ApprovalQueue approvalQueue;
    private final AuditService audit;
    private final long payTimeoutMs;
    private final long compensationApprovalCents;
    private final ObjectMapper mapper = new ObjectMapper();
    private final AtomicInteger seedSeq = new AtomicInteger(1);

    public OrderEngine(CheckpointStore checkpointStore,
                       IdempotencyService idempotency,
                       ApprovalQueue approvalQueue,
                       AuditService audit,
                       @Value("${app.pay-timeout-ms:60000}") long payTimeoutMs,
                       @Value("${app.compensation-approval-cents:500000}") long compensationApprovalCents) {
        this.checkpointStore = checkpointStore;
        this.idempotency = idempotency;
        this.approvalQueue = approvalQueue;
        this.audit = audit;
        this.payTimeoutMs = payTimeoutMs;
        this.compensationApprovalCents = compensationApprovalCents;
    }

    /**
     * 启动时扫描所有 run，把未完结订单的上下文从检查点捞回内存。
     * 注意：只恢复未完结的单，已关单/已取消的没必要占内存。
     */
    @PostConstruct
    public void recoverUnfinished() {
        for (String runId : checkpointStore.listRuns()) {
            Optional<Checkpoint> last = checkpointStore.loadLatest(runId);
            if (last.isEmpty()) {
                continue;
            }
            try {
                Order o = mapper.readValue(last.get().payload(), Order.class);
                if (!o.state().isTerminal()) {
                    orders.putIfAbsent(o.id, o);
                }
            } catch (Exception e) {
                System.err.println("[恢复] 检查点解析失败 run=" + runId + " : " + e.getMessage());
            }
        }
    }

    // ------------------------------------------------------------ 创建与推进

    public synchronized Order createOrder(String channel, String customer,
                                          String skuCode, String skuName, int qty, long amountCents) {
        String orderNo = "SO" + LocalDate.now().format(DateTimeFormatter.BASIC_ISO_DATE)
                + String.format("%04d", seedSeq.getAndIncrement() % 10000)
                + (int) (Math.random() * 90 + 10);
        Order o = Order.create(orderNo, channel, customer, skuCode, skuName, qty, amountCents);
        orders.put(o.id, o);
        checkpoint(o, "create");
        audit.record(o.id, "create", "系统", "创建订单",
                channel + " / " + customer + " / " + skuName + " × " + qty, 0, "OK");
        return o;
    }

    /**
     * 推进到下一个"需要外部动作"的停点。
     * CREATED → 风控 → 锁库；PAID → 拣货；SHIPPED → 在途；其余情况停住等人或外部回调。
     */
    public synchronized Order advance(String id) {
        Order o = require(id);
        if (o.state().isTerminal()) {
            throw new IllegalStateException("订单已终态，无需推进: " + o.state);
        }
        if (!o.validated) {
            validate(o);
        }
        if (o.state() == OrderState.CREATED) {
            reserve(o);
        } else if (o.state() == OrderState.PAID && !o.picked) {
            pick(o);
        } else if (o.state() == OrderState.SHIPPED) {
            transit(o);
        }
        return o;
    }

    /** 风控校验：数量与金额上限，超限直接取消（不锁库存） */
    private void validate(Order o) {
        long t0 = System.currentTimeMillis();
        if (o.qty > 5000 || o.amountCents > 5_000_000L) {
            o.anomalous = true;
            o.anomalyReason = "风控拦截：单笔数量或金额超限";
            transition(o, OrderState.CANCELLED, "cancel");
            audit.record(o.id, "validate", "风控", "拦截订单", o.anomalyReason,
                    System.currentTimeMillis() - t0, "REJECTED");
            return;
        }
        o.validated = true;
        o.touch();
        checkpoint(o, "validate");
        audit.record(o.id, "validate", "风控", "校验通过",
                "数量 " + o.qty + " / 金额 " + Order.yuan(o.amountCents), System.currentTimeMillis() - t0, "OK");
    }

    /** 锁定库存 */
    private void reserve(Order o) {
        transition(o, OrderState.RESERVED, "reserve");
        o.stockReserved = true;
        o.stockReleased = false;
        o.touch();
        checkpoint(o, "reserve");
        audit.record(o.id, "reserve", "库存中心", "锁定库存",
                o.warehouse + " 锁定 " + o.qty + " 件", 6, "OK");
    }

    /** 拣货：仓库分配批次并打包 */
    private void pick(Order o) {
        o.picked = true;
        o.touch();
        checkpoint(o, "pick");
        audit.record(o.id, "pick", "仓库", "拣货打包",
                "批次 B1 / " + o.qty + " 件", 12, "OK");
    }

    private void transit(Order o) {
        o.touch();
        checkpoint(o, "transit");
        audit.record(o.id, "transit", "物流", "揽收在途",
                o.carrier + " / " + o.waybillNo, 4, "OK");
    }

    // ------------------------------------------------------------ 支付（幂等）

    /**
     * 支付确认。幂等键 = 订单号 + 金额：同一订单重复支付返回同一支付流水号，
     * 不会在支付网关产生第二笔扣款。
     */
    public synchronized Order pay(String id) {
        Order o = require(id);
        if (o.state().isTerminal()) {
            throw new IllegalStateException("订单已终态，不能支付: " + o.state);
        }
        if (o.state().isPaidOrLater()) {
            // 已支付过：直接返回原支付流水，不重复扣款
            return o;
        }
        if (o.state() != OrderState.RESERVED) {
            o.state().requireTransitionTo(OrderState.PAID);
        }
        long t0 = System.currentTimeMillis();
        String bizKey = o.orderNo + ":PAY";
        String key = idempotency.key(bizKey, String.valueOf(o.amountCents));
        Map<String, String> res = idempotency.execute(key, bizKey,
                () -> Map.of("paymentNo", "PAY" + System.currentTimeMillis() % 100_000_000,
                        "amountCents", String.valueOf(o.amountCents)),
                m -> m.get("paymentNo") + "|" + m.get("amountCents"),
                s -> {
                    String[] parts = s.split("\\|");
                    return Map.of("paymentNo", parts[0], "amountCents", parts[1]);
                });
        o.paymentNo = res.get("paymentNo");
        o.paidCents = Long.parseLong(res.get("amountCents"));
        transition(o, OrderState.PAID, "pay");
        audit.record(o.id, "pay", "支付网关", "支付成功",
                o.paymentNo + " / " + Order.yuan(o.paidCents), System.currentTimeMillis() - t0, "OK");
        return o;
    }

    // ------------------------------------------------------------ 发货（幂等 + 补偿）

    /**
     * 发货。幂等键 = 订单号 + 批次（B1）：重复调用只产生一个运单。
     * 承运商拒收时执行补偿——回滚预留库存，订单回到 PAID 等待重试。
     *
     * @param simulateFail 演示用：强制本次发货失败
     */
    public synchronized Map<String, Object> ship(String id, boolean simulateFail) {
        Order o = require(id);
        if (o.state() == OrderState.SHIPPED || o.state() == OrderState.DELIVERED
                || o.state() == OrderState.CLOSED) {
            Map<String, Object> v = new LinkedHashMap<>();
            v.put("order", o.toView());
            v.put("duplicated", true);
            v.put("message", "订单已发货，返回原运单 " + o.waybillNo + "，未重复下单");
            return v;
        }
        o.state().requireTransitionTo(OrderState.SHIPPED);
        if (!o.picked) {
            pick(o);
        }

        long t0 = System.currentTimeMillis();
        boolean willFail = simulateFail || (o.qty >= 500 && o.shipAttempts == 0);
        if (willFail) {
            o.shipAttempts++;
            o.anomalous = true;
            o.anomalyReason = "承运商拒收：运单号冲突，库存已回滚";
            o.stockReserved = false;
            o.stockReleased = true;
            o.compensationCount++;
            o.touch();
            checkpoint(o, "compensate");
            audit.record(o.id, "ship", "物流网关", "发货失败并回滚库存",
                    o.anomalyReason, System.currentTimeMillis() - t0, "FAIL");
            if (o.amountCents >= compensationApprovalCents) {
                ApprovalItem item = approvalQueue.request(o.id, "RETRY_SHIP",
                        "大额订单发货失败，重试发货需人工确认：¥" + Order.yuan(o.amountCents),
                        o.amountCents, o.cpSeq);
                audit.record(o.id, "ship", "系统", "转人工审批",
                        "审批单 " + item.approvalId + " 已进入队列", 0, "PENDING");
            }
            Map<String, Object> v = new LinkedHashMap<>();
            v.put("order", o.toView());
            v.put("anomaly", true);
            v.put("message", "发货失败，已回滚库存并记录异常，可重试");
            return v;
        }

        String bizKey = o.orderNo + ":SHIP:B1";
        String key = idempotency.key(bizKey, o.skuCode + "x" + o.qty);
        String waybill = idempotency.execute(key, bizKey,
                () -> "SF" + String.format("%010d", Math.abs((o.orderNo + o.qty).hashCode()) % 10_000_000_000L),
                s -> s,
                s -> s);
        o.waybillNo = waybill;
        o.shipAttempts++;
        o.anomalous = false;
        transition(o, OrderState.SHIPPED, "ship");
        transit(o);
        audit.record(o.id, "ship", "物流网关", "发货成功",
                o.carrier + " 运单 " + waybill, System.currentTimeMillis() - t0, "OK");
        Map<String, Object> v = new LinkedHashMap<>();
        v.put("order", o.toView());
        v.put("duplicated", false);
        v.put("message", "已发货，运单号 " + waybill);
        return v;
    }

    /** 签收并结算关单 */
    public synchronized Order deliver(String id) {
        Order o = require(id);
        if (o.state() == OrderState.DELIVERED || o.state() == OrderState.CLOSED) {
            return o;
        }
        o.state().requireTransitionTo(OrderState.DELIVERED);
        transition(o, OrderState.DELIVERED, "deliver");
        audit.record(o.id, "deliver", "买家", "确认签收", o.customer + " 已签收", 0, "OK");
        transition(o, OrderState.CLOSED, "close");
        audit.record(o.id, "close", "结算中心", "结算关单",
                "实收 " + Order.yuan(o.paidCents), 3, "OK");
        return o;
    }

    // ------------------------------------------------------------ 补偿动作

    /** 手动释放预留库存（异常单的人工补偿） */
    public synchronized Order releaseStock(String id, String operator) {
        Order o = require(id);
        if (!o.stockReserved || o.stockReleased) {
            throw new IllegalStateException("该订单没有可释放的预留库存");
        }
        o.stockReserved = false;
        o.stockReleased = true;
        o.compensationCount++;
        o.touch();
        checkpoint(o, "release");
        audit.record(o.id, "release", operator, "释放预留库存",
                o.warehouse + " 释放 " + o.qty + " 件", 0, "OK");
        return o;
    }

    /** 重试发货：补偿后的订单重新走发货（库存需重新锁定） */
    public synchronized Map<String, Object> retryShip(String id) {
        Order o = require(id);
        if (!o.anomalous) {
            throw new IllegalStateException("订单无异常，无需重试发货");
        }
        if (o.stockReleased) {
            o.stockReserved = true;
            o.stockReleased = false;
            checkpoint(o, "reserve");
            audit.record(o.id, "reserve", "库存中心", "补偿后重新锁库",
                    "重新锁定 " + o.qty + " 件", 0, "OK");
        }
        o.anomalyReason = null;
        o.anomalous = false;
        return ship(id, false);
    }

    public synchronized Order cancel(String id, String reason, String operator) {
        Order o = require(id);
        if (o.state().isTerminal()) {
            throw new IllegalStateException("订单已终态，不能取消: " + o.state);
        }
        if (o.stockReserved && !o.stockReleased) {
            o.stockReserved = false;
            o.stockReleased = true;
        }
        transition(o, OrderState.CANCELLED, "cancel");
        audit.record(o.id, "cancel", operator, "取消订单", reason, 0, "OK");
        return o;
    }

    /**
     * 超时扫描：未支付订单超过阈值自动取消并释放库存。
     * 生产环境由定时任务触发，这里同时暴露手动接口，便于演示与测试。
     *
     * @return 本次被释放的订单
     */
    public synchronized List<Map<String, Object>> scanTimeouts() {
        List<Map<String, Object>> released = new ArrayList<>();
        for (Order o : orders.values()) {
            boolean unpaid = o.state() == OrderState.CREATED || o.state() == OrderState.RESERVED;
            if (unpaid && !o.state().isPaidOrLater() && o.ageMs() > payTimeoutMs) {
                o.stockReserved = false;
                o.stockReleased = true;
                o.anomalyReason = "超时未支付，库存自动释放";
                transition(o, OrderState.CANCELLED, "cancel");
                audit.record(o.id, "timeout-scan", "系统", "超时自动取消",
                        "超过 " + (payTimeoutMs / 1000) + "s 未支付，释放 " + o.qty + " 件", 0, "OK");
                released.add(o.toView());
            }
        }
        return released;
    }

    /**
     * 定时扫描：生产环境由调度器每 10s 触发一次。
     * 测试里直接调 {@link #scanTimeouts()}，不依赖调度器。
     */
    @org.springframework.scheduling.annotation.Scheduled(fixedDelayString = "${app.timeout-scan-interval-ms:10000}")
    public void scheduledTimeoutScan() {
        List<Map<String, Object>> released = scanTimeouts();
        if (!released.isEmpty()) {
            System.out.println("[超时扫描] 自动取消并释放库存 " + released.size() + " 单");
        }
    }

    // ------------------------------------------------------------ 审批门禁
    public Map<String, Object> approve(String approvalId, String operator, String comment) {
        ApprovalItem item = approvalQueue.get(approvalId);
        approvalQueue.decide(approvalId, ApprovalItem.Decision.APPROVED, operator, comment);
        Order o = orders.get(item.entityId);
        if (o == null) {
            throw new IllegalStateException("审批对应的订单不存在: " + item.entityId);
        }
        checkpoint(o, "approval");
        audit.record(o.id, "approval", operator, "批准补偿动作",
                comment == null ? "同意重试发货" : comment, 0, "APPROVED");
        Map<String, Object> result = retryShip(o.id);
        result.put("approval", item.toView());
        return result;
    }

    public Map<String, Object> reject(String approvalId, String operator, String comment) {
        ApprovalItem item = approvalQueue.get(approvalId);
        approvalQueue.decide(approvalId, ApprovalItem.Decision.REJECTED, operator, comment);
        Order o = orders.get(item.entityId);
        if (o != null) {
            cancel(o.id, "补偿申请被驳回：" + (comment == null ? "" : comment), operator);
        }
        Map<String, Object> v = new LinkedHashMap<>();
        v.put("approval", item.toView());
        v.put("order", o == null ? null : o.toView());
        return v;
    }

    // ------------------------------------------------------------ 崩溃 / 恢复

    /** 模拟进程被强杀：丢弃内存上下文，检查点仍在磁盘上 */
    public synchronized Map<String, Object> simulateCrash(String id) {
        Order o = require(id);
        int cpCount = checkpointStore.count(o.runId);
        orders.remove(id);
        audit.record(id, "crash", "演练", "模拟强杀进程",
                "内存上下文已丢弃，磁盘检查点保留 " + cpCount + " 条", 0, "CRASH");
        Map<String, Object> v = new LinkedHashMap<>();
        v.put("crashed", true);
        v.put("checkpointCount", cpCount);
        v.put("stateBeforeCrash", o.state);
        v.put("inMemory", orders.containsKey(id));
        return v;
    }

    /** 从最后一条检查点恢复上下文，并继续推进到下一个停点 */
    public synchronized Order resume(String id) {
        Order restored = restoreFromCheckpoint("RUN-" + id);
        if (restored == null) {
            throw new IllegalStateException("没有可恢复的检查点: " + id);
        }
        orders.put(restored.id, restored);
        audit.record(restored.id, "resume", "系统", "从检查点恢复",
                "恢复到第 " + restored.cpSeq + " 帧 / 状态 " + restored.state, 0, "OK");
        if (!restored.state().isTerminal()
                && (restored.state() == OrderState.CREATED || restored.state() == OrderState.PAID)) {
            return advance(restored.id);
        }
        return restored;
    }

    /** 从检查点文件重建订单上下文（重启恢复与 resume 共用） */
    public Order restoreFromCheckpoint(String runId) {
        Optional<Checkpoint> last = checkpointStore.loadLatest(runId);
        if (last.isEmpty()) {
            return null;
        }
        try {
            return mapper.readValue(last.get().payload(), Order.class);
        } catch (Exception e) {
            throw new IllegalStateException("检查点反序列化失败: " + runId, e);
        }
    }

    // ------------------------------------------------------------ 查询

    public Order require(String id) {
        Order o = orders.get(id);
        if (o == null) {
            throw new IllegalArgumentException("订单不存在: " + id);
        }
        return o;
    }

    public List<Order> list() {
        return orders.values().stream()
                .sorted((a, b) -> Long.compare(b.createdAtMillis, a.createdAtMillis))
                .toList();
    }

    public List<Map<String, Object>> listViews() {
        List<Map<String, Object>> list = new ArrayList<>();
        for (Order o : list()) {
            Map<String, Object> v = o.toView();
            v.put("overdue", (o.state() == OrderState.CREATED || o.state() == OrderState.RESERVED)
                    && o.ageMs() > payTimeoutMs);
            list.add(v);
        }
        return list;
    }

    public List<Map<String, Object>> checkpointsOf(String id) {
        List<Map<String, Object>> list = new ArrayList<>();
        for (Checkpoint cp : checkpointStore.loadAll("RUN-" + id)) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("seq", cp.seq());
            m.put("step", cp.step());
            m.put("state", cp.state());
            m.put("createdAt", cp.createdAt());
            list.add(m);
        }
        return list;
    }

    /** 已完成的步骤名集合，前端据此点亮流程条 */
    public Set<String> completedSteps(String id) {
        Set<String> done = new LinkedHashSet<>();
        for (Checkpoint cp : checkpointStore.loadAll("RUN-" + id)) {
            done.add(cp.step());
        }
        return done;
    }

    public Map<String, Object> detail(String id) {
        Order o = require(id);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("order", o.toView());
        m.put("checkpoints", checkpointsOf(id));
        m.put("completedSteps", completedSteps(id));
        m.put("flowSteps", FLOW_STEPS);
        m.put("approvals", approvalQueue.viewAll().stream()
                .filter(a -> id.equals(a.get("entityId"))).toList());
        m.put("audit", audit.view(id));
        List<String> keys = new ArrayList<>();
        for (String k : idempotency.snapshot().keySet()) {
            IdempotencyService.Entry e = idempotency.get(k);
            if (e != null && e.businessKey() != null && e.businessKey().startsWith(id + ":")) {
                keys.add(e.businessKey() + " " + e.status());
            }
        }
        m.put("idempotencyKeys", keys);
        return m;
    }

    public Map<String, Object> dashboard() {
        long pendingPay = 0, pendingShip = 0, signed = 0, anomalies = 0, gmv = 0;
        for (Order o : orders.values()) {
            if (o.state() == OrderState.RESERVED || o.state() == OrderState.CREATED) {
                pendingPay++;
            }
            if (o.state() == OrderState.PAID) {
                pendingShip++;
            }
            if (o.state() == OrderState.CLOSED || o.state() == OrderState.DELIVERED) {
                signed++;
            }
            if (o.anomalous) {
                anomalies++;
            }
            if (o.state() != OrderState.CANCELLED) {
                gmv += o.amountCents;
            }
        }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("total", orders.size());
        m.put("pendingPay", pendingPay);
        m.put("pendingShip", pendingShip);
        m.put("signed", signed);
        m.put("anomalies", anomalies);
        m.put("gmvYuan", Order.yuan(gmv));
        m.put("pendingApproval", approvalQueue.listPending().size());
        m.put("idempotencyEntries", idempotency.size());
        m.put("auditEvents", audit.count());
        m.put("checkpointRuns", checkpointStore.listRuns().size());
        m.put("payTimeoutSeconds", payTimeoutMs / 1000);
        m.put("approvalThresholdYuan", Order.yuan(compensationApprovalCents));
        return m;
    }

    // ------------------------------------------------------------ 内部工具

    /** 状态流转 + 检查点，一步到位。非法流转在 OrderState 里直接抛异常。 */
    private void transition(Order o, OrderState next, String step) {
        o.state().requireTransitionTo(next);
        o.setState(next);
        checkpoint(o, step);
    }

    /** 写检查点：seq 由磁盘已有条数 +1 得到，崩溃丢失半行也不会重号 */
    private void checkpoint(Order o, String step) {
        long seq = checkpointStore.count(o.runId) + 1;
        o.cpSeq = (int) seq;
        o.touch();
        checkpointStore.append(o.runId, seq, step, o.state, o);
    }

    // ------------------------------------------------------------ 演示数据

    /** 造 4 种状态的订单：待支付 / 待发货 / 已签收 / 发货失败待审批 */
    public synchronized Map<String, Object> seedDemo() {
        Order o1 = createOrder("天猫", "张伟", "SKU-A21", "无线蓝牙耳机 Pro", 2, 59900);
        advance(o1.id);

        Order o2 = createOrder("京东", "李娜", "SKU-B07", "机械键盘 87 键", 1, 42900);
        advance(o2.id);
        pay(o2.id);
        advance(o2.id);

        Order o3 = createOrder("抖音", "王强", "SKU-C13", "人体工学椅", 1, 129900);
        advance(o3.id);
        pay(o3.id);
        ship(o3.id, false);
        deliver(o3.id);

        Order o4 = createOrder("自营", "赵敏", "SKU-D09", "激光打印机", 520, 899000);
        advance(o4.id);
        pay(o4.id);
        ship(o4.id, true);

        List<Map<String, Object>> created = new ArrayList<>();
        for (Order o : List.of(o1, o2, o3, o4)) {
            created.add(o.toView());
        }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("created", created.size());
        m.put("orders", created);
        return m;
    }

    public synchronized void resetAll() {
        orders.clear();
        for (String runId : checkpointStore.listRuns()) {
            checkpointStore.clear(runId);
        }
        approvalQueue.clear();
        audit.reset();
    }
}
