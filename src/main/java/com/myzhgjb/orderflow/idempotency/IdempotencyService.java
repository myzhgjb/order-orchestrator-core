package com.myzhgjb.orderflow.idempotency;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * 幂等账本：保证"同一个订单只支付一次、只发一次货"。
 *
 * <p>订单链路最危险的窗口是「外部已成功、本地还没记账」。进程是被强杀的，
 * try/catch 拦不住，所以这里采用三段落账：</p>
 * <ol>
 *   <li>动作前把 key 以 RUNNING 落盘；</li>
 *   <li>执行外部动作（支付网关 / 物流下单）；</li>
 *   <li>结果以 DONE 落盘，缓存返回体。</li>
 * </ol>
 * <p>崩在 2、3 之间时，重启看到 RUNNING 不会当成"没做过"直接重放，
 * 而是先对账（查支付流水 / 查运单），确认生效就认账，否则才重做。</p>
 */
@Service
public class IdempotencyService {

    public enum Status { RUNNING, DONE, FAILED }

    public record Entry(String key, String businessKey, String status, String result, String updatedAt) {
        public Entry withStatus(Status s, String res) {
            return new Entry(key, businessKey, s.name(), res, java.time.Instant.now().toString());
        }
    }

    private final Path ledgerPath;
    private final ObjectMapper mapper = new ObjectMapper();
    private final Map<String, Entry> ledger = new ConcurrentHashMap<>();

    public IdempotencyService(@Value("${app.data-dir:./data}") String dataDir) {
        this.ledgerPath = Path.of(dataDir, "idempotency", "ledger.json");
        try {
            Files.createDirectories(ledgerPath.getParent());
            if (Files.exists(ledgerPath)) {
                Map<String, Entry> loaded = mapper.readValue(ledgerPath.toFile(),
                        new TypeReference<LinkedHashMap<String, Entry>>() {
                        });
                ledger.putAll(loaded);
            }
        } catch (IOException e) {
            throw new IllegalStateException("幂等账本加载失败", e);
        }
    }

    /** 稳定幂等键：业务键 + 内容摘要。参数变了就是不同 key，不会被误判重复 */
    public String key(String businessKey, String contentFingerprint) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest((businessKey + "|" + contentFingerprint)
                    .getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (byte b : digest) {
                sb.append(String.format("%02x", b));
            }
            return sb.substring(0, 24);
        } catch (Exception e) {
            throw new IllegalStateException("幂等键生成失败", e);
        }
    }

    public synchronized <T> T execute(String key, String businessKey,
                                      Supplier<T> action,
                                      Function<T, String> serialize,
                                      Function<String, T> deserialize,
                                      Supplier<T> reconcile) {
        Entry existing = ledger.get(key);
        if (existing != null && Status.DONE.name().equals(existing.status())) {
            return deserialize.apply(existing.result());
        }
        if (existing != null && Status.RUNNING.name().equals(existing.status())) {
            T reconciled = reconcile == null ? null : reconcile.get();
            if (reconciled != null) {
                ledger.put(key, existing.withStatus(Status.DONE, serialize.apply(reconciled)));
                persist();
                return reconciled;
            }
            // 对账查不到，说明上次确实没成功，可以安全重做
        }

        ledger.put(key, new Entry(key, businessKey, Status.RUNNING.name(), null,
                java.time.Instant.now().toString()));
        persist();

        T result = action.get();

        ledger.put(key, new Entry(key, businessKey, Status.DONE.name(), serialize.apply(result),
                java.time.Instant.now().toString()));
        persist();
        return result;
    }

    public synchronized <T> T execute(String key, String businessKey, Supplier<T> action,
                                      Function<T, String> serialize, Function<String, T> deserialize) {
        return execute(key, businessKey, action, serialize, deserialize, null);
    }

    public Entry get(String key) {
        return ledger.get(key);
    }

    public boolean isDone(String key) {
        Entry e = ledger.get(key);
        return e != null && Status.DONE.name().equals(e.status());
    }

    public Map<String, Entry> snapshot() {
        return Map.copyOf(ledger);
    }

    public int size() {
        return ledger.size();
    }

    private void persist() {
        try {
            Files.createDirectories(ledgerPath.getParent());
            mapper.writerWithDefaultPrettyPrinter().writeValue(ledgerPath.toFile(), ledger);
        } catch (IOException e) {
            throw new IllegalStateException("幂等账本写入失败，已中止外部动作", e);
        }
    }
}
