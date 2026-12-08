package com.myzhgjb.orderflow.approval;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 一条待审批记录。
 *
 * <p>补偿动作（回滚库存、重试发货）会真实改变资金与库存状态，
 * 所以不能由系统自己拍板：流程在这里暂停，上下文冻结进审批单。</p>
 */
public class ApprovalItem {

    public enum Decision { PENDING, APPROVED, REJECTED }

    public String approvalId;
    public String entityId;
    public String action;
    public String summary;
    public long amountCents;
    public int checkpointSeq;
    public String decision = Decision.PENDING.name();
    public String operator;
    public String comment;
    public String createdAt = Instant.now().toString();
    public String decidedAt;

    public ApprovalItem() {
    }

    public ApprovalItem(String approvalId, String entityId, String action,
                        String summary, long amountCents, int checkpointSeq) {
        this.approvalId = approvalId;
        this.entityId = entityId;
        this.action = action;
        this.summary = summary;
        this.amountCents = amountCents;
        this.checkpointSeq = checkpointSeq;
    }

    public boolean isPending() {
        return Decision.PENDING.name().equals(decision);
    }

    /**
     * 决策。重复决策必须抛异常——审批流最怕的就是"同一张单批两次"，
     * 第二次会绕过业务校验直接放行。
     */
    public void decide(Decision d, String operator, String comment) {
        if (!isPending()) {
            throw new IllegalStateException("该审批已处理，不能重复决策: " + approvalId);
        }
        this.decision = d.name();
        this.operator = operator;
        this.comment = comment;
        this.decidedAt = Instant.now().toString();
    }

    public Map<String, Object> toView() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("approvalId", approvalId);
        m.put("entityId", entityId);
        m.put("action", action);
        m.put("summary", summary);
        m.put("amountYuan", String.format("%.2f", amountCents / 100.0));
        m.put("checkpointSeq", checkpointSeq);
        m.put("decision", decision);
        m.put("operator", operator);
        m.put("comment", comment);
        m.put("createdAt", createdAt);
        m.put("decidedAt", decidedAt);
        return m;
    }
}
