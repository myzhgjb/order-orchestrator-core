package com.myzhgjb.orderflow.approval;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 人工审批门禁 + 持久化审批队列。
 *
 * <p>审批队列落在 approvals.json 里。如果只放内存，服务重启后订单仍停在
 * 「异常待补偿」，但审批记录已经丢了——这张单既不能批也不能驳，永久卡死。
 * 这类问题在真实系统里非常常见，所以持久化是硬性要求。</p>
 */
@Service
public class ApprovalQueue {

    private final Path storePath;
    private final ObjectMapper mapper = new ObjectMapper();
    private final Map<String, ApprovalItem> items = new ConcurrentHashMap<>();

    public ApprovalQueue(@Value("${app.data-dir:./data}") String dataDir) {
        this.storePath = Path.of(dataDir, "approvals", "approvals.json");
        load();
    }

    /** 从磁盘恢复审批队列。构造时即加载，重启后可继续处理历史待办。 */
    public void load() {
        if (!Files.exists(storePath)) {
            return;
        }
        try {
            List<Map<String, Object>> list = mapper.readValue(storePath.toFile(),
                    new TypeReference<List<Map<String, Object>>>() {
                    });
            for (Map<String, Object> m : list) {
                ApprovalItem a = new ApprovalItem();
                a.approvalId = str(m.get("approvalId"));
                a.entityId = str(m.get("entityId"));
                a.action = str(m.get("action"));
                a.summary = str(m.get("summary"));
                a.amountCents = m.get("amountCents") == null ? 0L : ((Number) m.get("amountCents")).longValue();
                a.checkpointSeq = m.get("checkpointSeq") == null ? 0 : ((Number) m.get("checkpointSeq")).intValue();
                a.decision = m.get("decision") == null ? "PENDING" : str(m.get("decision"));
                a.operator = str(m.get("operator"));
                a.comment = str(m.get("comment"));
                a.createdAt = str(m.get("createdAt"));
                a.decidedAt = str(m.get("decidedAt"));
                items.put(a.approvalId, a);
            }
        } catch (IOException e) {
            System.err.println("[审批] 历史加载失败: " + e.getMessage());
        }
    }

    public ApprovalItem request(String entityId, String action, String summary,
                                long amountCents, int checkpointSeq) {
        String id = "AP-" + java.util.UUID.randomUUID().toString().substring(0, 8);
        ApprovalItem item = new ApprovalItem(id, entityId, action, summary, amountCents, checkpointSeq);
        items.put(id, item);
        persist();
        return item;
    }

    public ApprovalItem get(String approvalId) {
        ApprovalItem a = items.get(approvalId);
        if (a == null) {
            throw new IllegalArgumentException("审批不存在: " + approvalId);
        }
        return a;
    }

    public ApprovalItem decide(String approvalId, ApprovalItem.Decision decision,
                               String operator, String comment) {
        ApprovalItem a = get(approvalId);
        a.decide(decision, operator, comment);
        persist();
        return a;
    }

    public List<ApprovalItem> listPending() {
        return items.values().stream()
                .filter(ApprovalItem::isPending)
                .sorted(Comparator.comparing((ApprovalItem a) -> a.createdAt).reversed())
                .toList();
    }

    public List<ApprovalItem> listAll() {
        return items.values().stream()
                .sorted(Comparator.comparing((ApprovalItem a) -> a.createdAt).reversed())
                .toList();
    }

    public List<Map<String, Object>> viewPending() {
        List<Map<String, Object>> list = new ArrayList<>();
        for (ApprovalItem a : listPending()) {
            list.add(a.toView());
        }
        return list;
    }

    public List<Map<String, Object>> viewAll() {
        List<Map<String, Object>> list = new ArrayList<>();
        for (ApprovalItem a : listAll()) {
            list.add(a.toView());
        }
        return list;
    }

    private void persist() {
        try {
            Files.createDirectories(storePath.getParent());
            List<Map<String, Object>> list = new ArrayList<>();
            for (ApprovalItem a : items.values()) {
                Map<String, Object> m = a.toView();
                m.put("amountCents", a.amountCents);
                m.put("checkpointSeq", a.checkpointSeq);
                list.add(m);
            }
            mapper.writerWithDefaultPrettyPrinter().writeValue(storePath.toFile(), list);
        } catch (IOException e) {
            throw new IllegalStateException("审批队列持久化失败", e);
        }
    }

    public void clear() {
        items.clear();
        try {
            Files.deleteIfExists(storePath);
        } catch (IOException ignore) {
            // 演示重置时忽略
        }
    }

    private static String str(Object o) {
        return o == null ? null : o.toString();
    }
}
