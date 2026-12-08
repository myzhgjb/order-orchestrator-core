package com.myzhgjb.orderflow.audit;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 审计与可观测：每步记录「谁 / 何时 / 哪一步 / 耗时 / 结果」，落盘 JSONL。
 *
 * <p>审计写失败不能阻断主流程，但要留在内存里可查——排查线上问题时，
 * 一份"少了一行"的审计日志比没有还危险，所以这里选择"内存保留 + 落盘尽力而为"。</p>
 */
@Service
public class AuditService {

    public record AuditEvent(String id, String entityId, String step, String actor,
                             String action, String detail, long durationMs,
                             String result, String at) {
    }

    private final Path auditPath;
    private final ObjectMapper mapper = new ObjectMapper();
    private final AtomicLong counter = new AtomicLong(1);
    private final List<AuditEvent> events = new CopyOnWriteArrayList<>();

    public AuditService(@Value("${app.data-dir:./data}") String dataDir) {
        this.auditPath = Path.of(dataDir, "audit", "events.jsonl");
        try {
            Files.createDirectories(auditPath.getParent());
            loadHistory();
        } catch (IOException e) {
            throw new IllegalStateException("审计目录创建失败", e);
        }
    }

    /** 重启后把历史审计读回内存，否则排查问题只能翻文件 */
    @SuppressWarnings("unchecked")
    private void loadHistory() throws IOException {
        if (!Files.exists(auditPath)) {
            return;
        }
        for (String line : Files.readAllLines(auditPath, StandardCharsets.UTF_8)) {
            if (line.isBlank()) {
                continue;
            }
            try {
                Map<String, Object> m = mapper.readValue(line, Map.class);
                events.add(new AuditEvent(
                        str(m.get("id")), str(m.get("entityId")), str(m.get("step")),
                        str(m.get("actor")), str(m.get("action")), str(m.get("detail")),
                        m.get("durationMs") == null ? 0 : ((Number) m.get("durationMs")).longValue(),
                        str(m.get("result")), str(m.get("at"))));
            } catch (Exception ignore) {
                // 崩溃可能留下半行，跳过
            }
        }
        counter.set(events.size() + 1L);
    }

    public AuditEvent record(String entityId, String step, String actor,
                             String action, String detail, long durationMs, String result) {
        AuditEvent e = new AuditEvent("EV-" + counter.getAndIncrement(), entityId, step, actor,
                action, detail, durationMs, result, java.time.Instant.now().toString());
        events.add(e);
        append(e);
        return e;
    }

    private void append(AuditEvent e) {
        try {
            Files.writeString(auditPath, mapper.writeValueAsString(e) + System.lineSeparator(),
                    StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException ex) {
            System.err.println("[审计] 落盘失败: " + ex.getMessage());
        }
    }

    public List<Map<String, Object>> view(String entityId) {
        List<Map<String, Object>> list = new ArrayList<>();
        for (AuditEvent e : events) {
            if (entityId != null && !entityId.equals(e.entityId())) {
                continue;
            }
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", e.id());
            m.put("entityId", e.entityId());
            m.put("step", e.step());
            m.put("actor", e.actor());
            m.put("action", e.action());
            m.put("detail", e.detail());
            m.put("durationMs", e.durationMs());
            m.put("result", e.result());
            m.put("at", e.at());
            list.add(m);
        }
        return list;
    }

    public int count() {
        return events.size();
    }

    public void reset() {
        events.clear();
    }

    private static String str(Object o) {
        return o == null ? null : o.toString();
    }
}
