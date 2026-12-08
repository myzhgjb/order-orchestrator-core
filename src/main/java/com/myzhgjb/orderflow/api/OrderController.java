package com.myzhgjb.orderflow.api;

import com.myzhgjb.orderflow.approval.ApprovalQueue;
import com.myzhgjb.orderflow.engine.OrderEngine;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 订单编排工作台接口。
 *
 * <p>写接口全部是明确的业务动作（支付 / 发货 / 补偿），不接受任意脚本或 SQL，
 * 避免工作台变成"能改库的远程终端"。</p>
 */
@RestController
@RequestMapping("/api")
public class OrderController {

    private final OrderEngine engine;
    private final ApprovalQueue approvalQueue;

    public OrderController(OrderEngine engine, ApprovalQueue approvalQueue) {
        this.engine = engine;
        this.approvalQueue = approvalQueue;
    }

    @GetMapping("/dashboard")
    public Map<String, Object> dashboard() {
        return engine.dashboard();
    }

    @GetMapping("/orders")
    public List<Map<String, Object>> orders() {
        return engine.listViews();
    }

    @GetMapping("/orders/{id}")
    public Map<String, Object> detail(@PathVariable String id) {
        return engine.detail(id);
    }

    public record CreateRequest(String channel, String customer, String skuCode,
                                String skuName, Integer qty, BigDecimal amountYuan) {
    }

    @PostMapping("/orders")
    public Map<String, Object> create(@RequestBody(required = false) CreateRequest req) {
        CreateRequest r = req == null ? new CreateRequest(null, null, null, null, null, null) : req;
        long cents = r.amountYuan() == null ? 19900
                : r.amountYuan().multiply(BigDecimal.valueOf(100)).longValue();
        var order = engine.createOrder(
                blank(r.channel(), "自营"),
                blank(r.customer(), "访客用户"),
                blank(r.skuCode(), "SKU-NEW"),
                blank(r.skuName(), "默认商品"),
                r.qty() == null || r.qty() <= 0 ? 1 : r.qty(),
                cents);
        return Map.of("order", order.toView());
    }

    @PostMapping("/orders/{id}/advance")
    public Map<String, Object> advance(@PathVariable String id) {
        return Map.of("order", engine.advance(id).toView());
    }

    @PostMapping("/orders/{id}/pay")
    public Map<String, Object> pay(@PathVariable String id) {
        return Map.of("order", engine.pay(id).toView());
    }

    @PostMapping("/orders/{id}/ship")
    public Map<String, Object> ship(@PathVariable String id,
                                    @RequestParam(defaultValue = "false") boolean fail) {
        return engine.ship(id, fail);
    }

    @PostMapping("/orders/{id}/deliver")
    public Map<String, Object> deliver(@PathVariable String id) {
        return Map.of("order", engine.deliver(id).toView());
    }

    @PostMapping("/orders/{id}/release-stock")
    public Map<String, Object> releaseStock(@PathVariable String id,
                                            @RequestParam(defaultValue = "仓库主管") String operator) {
        return Map.of("order", engine.releaseStock(id, operator).toView());
    }

    @PostMapping("/orders/{id}/retry-ship")
    public Map<String, Object> retryShip(@PathVariable String id) {
        return engine.retryShip(id);
    }

    @PostMapping("/orders/{id}/cancel")
    public Map<String, Object> cancel(@PathVariable String id,
                                      @RequestParam(defaultValue = "人工取消") String reason) {
        return Map.of("order", engine.cancel(id, reason, "运营").toView());
    }

    @PostMapping("/orders/{id}/crash")
    public Map<String, Object> crash(@PathVariable String id) {
        return engine.simulateCrash(id);
    }

    @PostMapping("/orders/{id}/resume")
    public Map<String, Object> resume(@PathVariable String id) {
        return Map.of("order", engine.resume(id).toView());
    }

    @PostMapping("/scan-timeouts")
    public Map<String, Object> scanTimeouts() {
        List<Map<String, Object>> released = engine.scanTimeouts();
        return Map.of("released", released, "count", released.size());
    }

    @GetMapping("/approvals")
    public List<Map<String, Object>> approvals() {
        return approvalQueue.viewAll();
    }

    public record DecisionRequest(String operator, String comment) {
    }

    @PostMapping("/approvals/{approvalId}/approve")
    public Map<String, Object> approve(@PathVariable String approvalId,
                                       @RequestBody(required = false) DecisionRequest req) {
        String operator = req == null || req.operator() == null ? "财务主管" : req.operator();
        return engine.approve(approvalId, operator, req == null ? "同意重试发货" : req.comment());
    }

    @PostMapping("/approvals/{approvalId}/reject")
    public Map<String, Object> reject(@PathVariable String approvalId,
                                      @RequestBody(required = false) DecisionRequest req) {
        String operator = req == null || req.operator() == null ? "财务主管" : req.operator();
        return engine.reject(approvalId, operator,
                req == null ? "金额过大，转线下处理" : req.comment());
    }

    @PostMapping("/seed")
    public Map<String, Object> seed() {
        return engine.seedDemo();
    }

    @PostMapping("/reset")
    public Map<String, Object> reset() {
        engine.resetAll();
        return Map.of("ok", true, "message", "演示数据已重置");
    }

    /** 统一异常出口：业务异常翻译成可读 JSON，而不是 500 堆栈 */
    @ExceptionHandler
    public ResponseEntity<Map<String, Object>> handle(Exception e) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("error", e.getClass().getSimpleName());
        body.put("message", e.getMessage());
        return ResponseEntity.badRequest().body(body);
    }

    private static String blank(String v, String fallback) {
        return v == null || v.isBlank() ? fallback : v;
    }
}
