package com.myzhgjb.orderflow.checkpoint;

/**
 * 一条检查点：长任务每完成一步就追加一条，形成可回放、可恢复的历史。
 *
 * @param runId   run 标识（本项目与订单号一一对应）
 * @param seq     递增序号，用于检测丢帧
 * @param step    步骤名（create / reserve / pay / ship ...）
 * @param state   该步完成后的业务状态
 * @param payload 完整上下文快照（JSON）
 */
public record Checkpoint(
        String runId,
        long seq,
        String step,
        String state,
        String payload,
        String createdAt
) {
}
