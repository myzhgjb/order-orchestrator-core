package com.myzhgjb.orderflow;

import com.myzhgjb.orderflow.approval.ApprovalItem;
import com.myzhgjb.orderflow.approval.ApprovalQueue;
import com.myzhgjb.orderflow.audit.AuditService;
import com.myzhgjb.orderflow.checkpoint.Checkpoint;
import com.myzhgjb.orderflow.checkpoint.CheckpointStore;
import com.myzhgjb.orderflow.domain.Order;
import com.myzhgjb.orderflow.engine.OrderEngine;
import com.myzhgjb.orderflow.idempotency.IdempotencyService;
import com.myzhgjb.orderflow.statemachine.OrderState;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 订单编排核心行为测试：状态机、检查点、幂等、补偿、审批门禁。
 */
class OrderFlowTest {

    @TempDir
    Path tmp;

    private OrderEngine engine;
    private CheckpointStore store;
    private ApprovalQueue approvals;
    private IdempotencyService idem;

    private OrderEngine engine(long payTimeoutMs, long approvalCents) {
        String dir = tmp.toString();
        store = new CheckpointStore(dir);
        approvals = new ApprovalQueue(dir);
        idem = new IdempotencyService(dir);
        engine = new OrderEngine(store, idem, approvals,
                new AuditService(dir), payTimeoutMs, approvalCents);
        return engine;
    }

    @AfterEach
    void tearDown() {
        engine = null;
    }

    @Test
    @DisplayName("状态机：CREATED 不能直接跳到 SHIPPED")
    void illegalTransitionRejected() {
        OrderState s = OrderState.CREATED;
        assertThrows(IllegalStateException.class, () -> s.requireTransitionTo(OrderState.SHIPPED));
        assertThrows(IllegalStateException.class, () -> s.requireTransitionTo(OrderState.CLOSED));
        assertEquals(OrderState.RESERVED, s.requireTransitionTo(OrderState.RESERVED));
        assertTrue(OrderState.CANCELLED.isTerminal());
        assertFalse(OrderState.PAID.isTerminal());
    }

    @Test
    @DisplayName("完整链路：创建→锁库→支付→发货→签收→关单，检查点连续")
    void fullLifecycle() {
        OrderEngine e = engine(60_000, 500_000);
        Order o = e.createOrder("天猫", "张伟", "SKU-A", "耳机", 2, 59_900);
        e.advance(o.id);
        assertEquals(OrderState.RESERVED, e.require(o.id).state());
        e.pay(o.id);
        assertEquals(OrderState.PAID, e.require(o.id).state());
        e.advance(o.id);
        assertTrue(e.require(o.id).picked);
        e.ship(o.id, false);
        assertEquals(OrderState.SHIPPED, e.require(o.id).state());
        e.deliver(o.id);
        assertEquals(OrderState.CLOSED, e.require(o.id).state());

        List<Checkpoint> cps = store.loadAll("RUN-" + o.id);
        assertTrue(cps.size() >= 8, "检查点应覆盖 8 步，实际 " + cps.size());
        for (int i = 0; i < cps.size(); i++) {
            assertEquals(i + 1, cps.get(i).seq(), "检查点序号必须从 1 连续递增");
        }
        assertEquals(0, store.firstGap("RUN-" + o.id));
    }

    @Test
    @DisplayName("支付幂等：重复支付只产生一笔流水")
    void payIsIdempotent() {
        OrderEngine e = engine(60_000, 500_000);
        Order o = e.createOrder("京东", "李娜", "SKU-B", "键盘", 1, 42_900);
        e.advance(o.id);
        String first = e.pay(o.id).paymentNo;
        String second = e.pay(o.id).paymentNo;
        assertNotNull(first);
        assertEquals(first, second, "重复支付必须返回同一支付流水号");
        assertEquals(1, countKeys(o.id + ":PAY"));
    }

    @Test
    @DisplayName("发货幂等：同一订单只发一次货，重复调用返回原运单")
    void shipIsIdempotent() {
        OrderEngine e = engine(60_000, 500_000);
        Order o = e.createOrder("抖音", "王强", "SKU-C", "工装裤", 3, 39_900);
        e.advance(o.id);
        e.pay(o.id);
        Map<String, Object> first = e.ship(o.id, false);
        Map<String, Object> second = e.ship(o.id, false);
        String w1 = ((Map<?, ?>) first.get("order")).get("waybillNo").toString();
        String w2 = ((Map<?, ?>) second.get("order")).get("waybillNo").toString();
        assertEquals(w1, w2);
        assertEquals(Boolean.TRUE, second.get("duplicated"));
        assertEquals(1, store.loadAll("RUN-" + o.id).stream()
                .filter(c -> c.step().equals("ship")).count(), "ship 步骤只能出现一次");
    }

    @Test
    @DisplayName("未支付直接发货被拒绝")
    void shipBeforePayRejected() {
        OrderEngine e = engine(60_000, 500_000);
        Order o = e.createOrder("自营", "赵敏", "SKU-D", "打印机", 1, 89_900);
        e.advance(o.id);
        IllegalStateException ex = assertThrows(IllegalStateException.class, () -> e.ship(o.id, false));
        assertTrue(ex.getMessage().contains("非法状态流转"));
    }

    @Test
    @DisplayName("发货失败补偿：回滚预留库存并生成待审批")
    void shipFailureCompensates() {
        OrderEngine e = engine(60_000, 500_000);
        Order o = e.createOrder("自营", "赵敏", "SKU-D", "打印机", 520, 899_000);
        e.advance(o.id);
        e.pay(o.id);
        Map<String, Object> r = e.ship(o.id, true);
        assertEquals(Boolean.TRUE, r.get("anomaly"));
        Order after = e.require(o.id);
        assertEquals(OrderState.PAID, after.state());
        assertTrue(after.stockReleased);
        assertFalse(after.stockReserved);
        assertTrue(after.anomalous);
        assertEquals(1, approvals.listPending().size());
        assertEquals("RETRY_SHIP", approvals.listPending().get(0).action);
    }

    @Test
    @DisplayName("超时未支付：定时扫描自动取消并释放库存")
    void timeoutScanReleasesStock() {
        OrderEngine e = engine(-1, 500_000);
        Order o = e.createOrder("天猫", "超时客户", "SKU-E", "台灯", 4, 12_900);
        e.advance(o.id);
        assertTrue(e.require(o.id).stockReserved);
        List<Map<String, Object>> released = e.scanTimeouts();
        assertEquals(1, released.size());
        Order after = e.require(o.id);
        assertEquals(OrderState.CANCELLED, after.state());
        assertTrue(after.stockReleased);
        assertFalse(after.stockReserved);
    }

    @Test
    @DisplayName("崩溃后从检查点恢复：上下文与帧号一致")
    void crashThenResume() {
        OrderEngine e = engine(60_000, 500_000);
        Order o = e.createOrder("天猫", "恢复客户", "SKU-F", "移动电源", 2, 15_900);
        e.advance(o.id);
        int seqBefore = e.require(o.id).cpSeq;
        Map<String, Object> crash = e.simulateCrash(o.id);
        assertEquals(Boolean.TRUE, crash.get("crashed"));
        assertThrows(IllegalArgumentException.class, () -> e.require(o.id), "内存上下文应已丢弃");

        Order resumed = e.resume(o.id);
        assertEquals(OrderState.RESERVED, resumed.state());
        assertEquals(seqBefore, resumed.cpSeq);
        assertEquals(o.id, e.require(o.id).id);
    }

    @Test
    @DisplayName("检查点半行损坏不影响恢复")
    void corruptedCheckpointLineSkipped() throws Exception {
        OrderEngine e = engine(60_000, 500_000);
        Order o = e.createOrder("天猫", "损坏客户", "SKU-G", "数据线", 1, 3900);
        Path file = store.getBaseDir().resolve("RUN-" + o.id + ".jsonl");
        Files.writeString(file, "{\"runId\":\"RUN-" + o.id + "\",\"seq\":2,\"step\":\"re",
                StandardCharsets.UTF_8, StandardOpenOption.APPEND);
        List<Checkpoint> cps = store.loadAll("RUN-" + o.id);
        assertEquals(1, cps.size(), "半行 JSON 应被跳过");
        assertEquals("create", cps.get(0).step());
        // 后续写检查点不重号
        e.advance(o.id);
        List<Checkpoint> after = store.loadAll("RUN-" + o.id);
        assertTrue(after.stream().anyMatch(c -> c.step().equals("reserve")));
        assertEquals(0, store.firstGap("RUN-" + o.id));
    }

    @Test
    @DisplayName("审批门禁：批准后重试发货成功，重复决策抛异常")
    void approvalGateResumesShip() {
        OrderEngine e = engine(60_000, 500_000);
        Order o = e.createOrder("自营", "大额客户", "SKU-H", "服务器", 600, 1_288_000);
        e.advance(o.id);
        e.pay(o.id);
        e.ship(o.id, true);
        ApprovalItem item = approvals.listPending().get(0);
        Map<String, Object> r = e.approve(item.approvalId, "财务主管", "同意重试");
        Order after = e.require(o.id);
        assertEquals(OrderState.SHIPPED, after.state());
        assertNotNull(after.waybillNo);
        assertFalse(after.anomalous);
        assertNotNull(r.get("approval"));
        assertThrows(IllegalStateException.class,
                () -> e.approve(item.approvalId, "财务主管", "再批一次"));
    }

    @Test
    @DisplayName("审批队列持久化：新实例能加载待办与已决记录")
    void approvalQueuePersists() {
        OrderEngine e = engine(60_000, 500_000);
        Order a = e.createOrder("自营", "甲", "SKU-I", "货架", 700, 900_000);
        e.advance(a.id);
        e.pay(a.id);
        e.ship(a.id, true);
        Order b = e.createOrder("自营", "乙", "SKU-J", "托盘", 800, 700_000);
        e.advance(b.id);
        e.pay(b.id);
        e.ship(b.id, true);
        String approvedId = approvals.listPending().get(0).approvalId;
        e.approve(approvedId, "财务主管", "同意");

        ApprovalQueue reloaded = new ApprovalQueue(tmp.toString());
        List<ApprovalItem> all = reloaded.listAll();
        assertEquals(2, all.size());
        assertEquals(1, reloaded.listPending().size());
        assertTrue(all.stream().anyMatch(x -> x.approvalId.equals(approvedId)
                && "APPROVED".equals(x.decision)));
    }

    @Test
    @DisplayName("补偿动作：库存只能释放一次")
    void releaseStockOnlyOnce() {
        OrderEngine e = engine(60_000, 500_000);
        Order o = e.createOrder("天猫", "释放客户", "SKU-K", "显示器", 5, 199_900);
        e.advance(o.id);
        e.releaseStock(o.id, "仓库主管");
        assertTrue(e.require(o.id).stockReleased);
        assertThrows(IllegalStateException.class, () -> e.releaseStock(o.id, "仓库主管"));
    }

    @Test
    @DisplayName("仪表盘统计正确反映各状态数量")
    void dashboardCounts() {
        OrderEngine e = engine(60_000, 500_000);
        e.seedDemo();
        Map<String, Object> d = e.dashboard();
        assertEquals(4, d.get("total"));
        assertEquals(1L, d.get("pendingPay"));
        // 待发货 = 正常待发货 1 单 + 发货失败回滚到 PAID 的异常单 1 单
        assertEquals(2L, d.get("pendingShip"));
        assertEquals(1L, d.get("signed"));
        assertEquals(1L, d.get("anomalies"));
        assertEquals("11317.00", d.get("gmvYuan"));
        assertTrue(Long.parseLong(d.get("pendingApproval").toString()) >= 1);
        assertTrue(store.listRuns().size() >= 4);
    }

    /** 统计幂等账本里某个业务键的条目数 */
    private int countKeys(String businessKey) {
        return (int) idem.snapshot().values().stream()
                .filter(x -> businessKey.equals(x.businessKey()))
                .count();
    }
}
