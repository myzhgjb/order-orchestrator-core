package com.myzhgjb.orderflow.checkpoint;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.stream.Stream;

/**
 * 检查点存储：append-only JSONL 文件，对标 LangGraph 的 AsyncPostgresSaver。
 *
 * <p>三条硬要求，缺一条长任务就不敢重启：</p>
 * <ul>
 *   <li><b>同步落盘</b>：append 返回时数据已经在文件里，不是先进内存队列；</li>
 *   <li><b>抗损坏</b>：进程被 kill -9 可能写出半行 JSON，读取时逐行解析、跳过坏行，
 *       回退到最后一条完好检查点；</li>
 *   <li><b>可扫描</b>：启动时能枚举所有 run，找出未完结任务重建上下文。</li>
 * </ul>
 */
@Component
public class CheckpointStore {

    private final Path baseDir;
    private final ObjectMapper mapper = new ObjectMapper();
    private final Object writeLock = new Object();

    public CheckpointStore(@Value("${app.data-dir:./data}") String dataDir) {
        this.baseDir = Path.of(dataDir, "checkpoints");
        try {
            Files.createDirectories(baseDir);
        } catch (IOException e) {
            throw new IllegalStateException("无法创建检查点目录: " + baseDir.toAbsolutePath(), e);
        }
    }

    private Path fileOf(String runId) {
        return baseDir.resolve(runId + ".jsonl");
    }

    /**
     * 追加一条检查点。序列化或写入失败直接抛异常——宁可这一步失败，
     * 也不能"以为写成功了"继续往下跑，否则恢复时会丢一帧。
     */
    public Checkpoint append(String runId, long seq, String step, String state, Object snapshot) {
        try {
            String payload = snapshot instanceof String s ? s : mapper.writeValueAsString(snapshot);
            Checkpoint cp = new Checkpoint(runId, seq, step, state, payload,
                    java.time.Instant.now().toString());
            String line = mapper.writeValueAsString(cp) + System.lineSeparator();
            synchronized (writeLock) {
                Files.writeString(fileOf(runId), line, StandardCharsets.UTF_8,
                        StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            }
            return cp;
        } catch (IOException e) {
            throw new IllegalStateException("检查点写入失败，已中止流程: " + e.getMessage(), e);
        }
    }

    /** 读取全部完好检查点，跳过崩溃留下的半行 */
    public List<Checkpoint> loadAll(String runId) {
        Path file = fileOf(runId);
        List<Checkpoint> result = new ArrayList<>();
        if (!Files.exists(file)) {
            return result;
        }
        try {
            for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
                if (line.isBlank()) {
                    continue;
                }
                try {
                    result.add(mapper.readValue(line, Checkpoint.class));
                } catch (Exception ignore) {
                    // 半行 JSON：跳过，继续用上一条完好检查点
                }
            }
        } catch (IOException e) {
            throw new IllegalStateException("检查点读取失败: " + file, e);
        }
        result.sort(Comparator.comparingLong(Checkpoint::seq));
        return result;
    }

    public Optional<Checkpoint> loadLatest(String runId) {
        List<Checkpoint> all = loadAll(runId);
        return all.isEmpty() ? Optional.empty() : Optional.of(all.get(all.size() - 1));
    }

    /** 启动时枚举磁盘上所有 run */
    public List<String> listRuns() {
        List<String> runs = new ArrayList<>();
        if (!Files.exists(baseDir)) {
            return runs;
        }
        try (Stream<Path> stream = Files.list(baseDir)) {
            stream.filter(p -> p.toString().endsWith(".jsonl"))
                    .forEach(p -> runs.add(p.getFileName().toString().replace(".jsonl", "")));
        } catch (IOException e) {
            throw new IllegalStateException("扫描检查点目录失败", e);
        }
        return runs;
    }

    /** 断链检测：正常 seq 应为 1,2,3…，返回第一个缺口（0 表示连续） */
    public long firstGap(String runId) {
        long expect = 1;
        for (Checkpoint cp : loadAll(runId)) {
            if (cp.seq() != expect) {
                return expect;
            }
            expect++;
        }
        return 0;
    }

    public int count(String runId) {
        return loadAll(runId).size();
    }

    public void clear(String runId) {
        try {
            Files.deleteIfExists(fileOf(runId));
        } catch (IOException e) {
            throw new IllegalStateException("清理检查点失败", e);
        }
    }

    public Path getBaseDir() {
        return baseDir;
    }
}
