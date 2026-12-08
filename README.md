# order-orchestrator · 订单全流程编排

把一个订单从下单到签收的 8 个步骤串成可恢复的长任务：状态机管流转、检查点管恢复、幂等账本管"只发一次货"、补偿面板管发货失败。

## 一、这个项目想解决什么

订单全链路编排最难的不是"调用接口"，而是三件事：

1. **状态说不清**：锁库成功但支付超时，订单到底该释放库存还是继续等？没有显式状态机就只能靠 if-else 拍脑袋。
2. **重复副作用**：用户连点两次"发货"，或者网关超时后重试，仓库就出两个运单、扣两次库存。
3. **崩溃后接不上**：进程被重启，内存里的上下文全丢，单据永远停在中间态。

本项目的做法是把这三件事变成工程约束：8 步状态机 + 每步 JSONL 检查点 + 幂等账本 + 人工审批门禁。

## 二、核心工程点

### 1. 8 步显式状态机，非法跳步直接拒绝

`OrderState` 把状态与合法流转写成白名单（`CREATED → RESERVED → PAID → SHIPPED → DELIVERED → CLOSED`，任意未支付态可 `CANCELLED`）。`requireTransitionTo()` 遇到非法跳步抛 `IllegalStateException`，例如 `CREATED → SHIPPED` 会被拒："非法状态流转: CREATED -> SHIPPED，允许的下一个状态: [RESERVED, CANCELLED]"。

效果：机器人式推进变成"只能沿白名单走"，崩溃恢复时也能从状态直接推断下一步。

### 2. 每步落检查点，半行损坏也能恢复

`CheckpointStore` 把每步完成后的完整订单快照追加到 `data/checkpoints/RUN-<订单号>.jsonl`。seq 由"磁盘已有条数 + 1"计算，崩溃写坏一行也不会重号；读取时逐行解析、跳过坏行（测试 `corruptedCheckpointLineSkipped` 覆盖）。

启动时 `@PostConstruct recoverUnfinished()` 扫描所有 run，把未完结订单的上下文从最后一条检查点捞回内存。

### 3. 支付与发货幂等：幂等键 = 订单号 + 批次

`IdempotencyService` 采用 RUNNING → 执行 → DONE 三段落账：

- 支付键 `SOxxx:PAY`，内容摘要参与哈希，重复支付返回同一支付流水号；
- 发货键 `SOxxx:SHIP:B1`（批次固定 B1），重复点击返回同一运单，`ship` 检查点只出现一次。

效果实测：连续两次 `POST /api/orders/{id}/ship` 均返回 `duplicated: true` 与原运单 `SF1511612991`，检查点中 `ship` 只有 1 条。

### 4. 超时未支付自动释放库存

`@Scheduled` 每 10s 扫描一次（演示阈值 90s），未支付且超时的订单自动取消并归还库存，审计里留一条"超时自动取消"。也可以手动 `POST /api/scan-timeouts` 触发——截图里就看到启动后自动释放了 1 单。

### 5. 发货失败的补偿与审批门禁

承运商拒收时：`stockReserved=false`、`stockReleased=true`、状态回到 `PAID`、写一条 `compensate` 检查点；订单金额 ≥ ¥5000 时自动生成审批单（`RETRY_SHIP`），必须人工批准后才能重新锁库并重试发货。审批队列落 `data/approvals/approvals.json`，重启后仍在（测试 `approvalQueuePersists` 用第二个实例验证）。

## 三、架构

```
                  ┌──────────────────────────────────────────────┐
 浏览器工作台 ──► │  OrderController  (REST /api/*)              │
 (原生 HTML/JS)   └───────┬──────────────────────────────────────┘
                          │
                  ┌───────▼──────────────────────────────────────┐
                  │  OrderEngine  8 步链路编排                    │
                  │  create→validate→reserve→pay→pick→ship→     │
                  │  transit→deliver→close                      │
                  └──┬────────┬─────────┬──────────┬────────────┘
                     │        │         │          │
             ┌───────▼──┐ ┌───▼─────┐ ┌─▼───────┐ ┌▼─────────────┐
             │Checkpoint│ │Idempot- │ │Approval │ │AuditService  │
             │Store     │ │encySvc  │ │Queue    │ │events.jsonl  │
             │JSONL     │ │ledger   │ │approvals│ │              │
             └──────────┘ └─────────┘ └─────────┘ └──────────────┘
```

状态流转：

```
CREATED ──validate──► (校验通过) ──reserve──► RESERVED ──pay──► PAID
   │                                               │              │
   │ 风控拦截/超时                                  │ 超时          │ ship
   ▼                                               ▼              ▼
CANCELLED ◄────────────────────────────────────────────────── SHIPPED
                                                                  │ deliver
                                            CLOSED ◄── close ── DELIVERED
PAID ──发货失败──► PAID（回滚库存 + compensate 检查点 + 条件性审批）
```

## 四、目录结构

```
order-orchestrator
├── pom.xml
├── src/main/java/com/myzhgjb/orderflow
│   ├── OrderFlowApplication.java
│   ├── api/OrderController.java          REST 接口 + 统一异常出口
│   ├── approval/{ApprovalItem,ApprovalQueue}.java
│   ├── audit/AuditService.java
│   ├── checkpoint/{Checkpoint,CheckpointStore}.java
│   ├── domain/Order.java                 订单聚合根（可 JSON 快照）
│   ├── engine/OrderEngine.java           8 步编排 / 幂等 / 补偿 / 超时扫描
│   ├── idempotency/IdempotencyService.java
│   └── statemachine/OrderState.java
├── src/main/resources
│   ├── application.yml
│   └── static/{index.html,style.css,app.js}
├── src/test/java/com/myzhgjb/orderflow/OrderFlowTest.java
└── screenshots/
```

## 五、运行

### 1. 环境要求

JDK 17、Maven 3.9+。无需数据库、无需 npm、无 CDN 依赖。

### 2. 打包

```bash
export PATH="$HOME/.workbuddy/binaries/maven/apache-maven-3.9.9/bin:$PATH"
env -u http_proxy -u https_proxy -u HTTP_PROXY -u HTTPS_PROXY mvn -B clean package -DskipTests
```

真实输出（节选）：

```
[INFO] Building order-orchestrator 1.0.0
[INFO] --- spring-boot:3.2.5:repackage (repackage) @ order-orchestrator ---
[INFO] BUILD SUCCESS
[INFO] Total time:  28.791 s
```

### 3. 启动

```bash
java -jar target/order-orchestrator-1.0.0.jar --server.port=8121
```

真实启动日志：

```
Tomcat started on port 8121 (http) with context path ''
Started OrderFlowApplication in 4.47 seconds (process running for 5.802)
[超时扫描] 自动取消并释放库存 1 单
```

> 最后一行是演示：造完数据后 90s 未支付的那张单被定时任务自动取消并归还库存。

### 4. 打开工作台 / 调接口

浏览器打开 `http://127.0.0.1:8121/`，先点「一键造演示单」。

```bash
# 造 4 种状态的演示单（待支付 / 待发货 / 已签收 / 发货失败待审批）
curl -X POST http://127.0.0.1:8121/api/seed

# 连续两次发货，验证幂等：第二次返回 duplicated=true 与原运单
curl -X POST http://127.0.0.1:8121/api/orders/SO20261208000418/ship
curl -X POST http://127.0.0.1:8121/api/orders/SO20261208000418/ship

# 大额异常单批准补偿
curl "http://127.0.0.1:8121/api/approvals"
curl -X POST http://127.0.0.1:8121/api/approvals/AP-efc1430d/approve \
  -H "Content-Type: application/json" -d '{"operator":"财务主管","comment":"同意重试"}'
```

### 5. 跑测试

```bash
env -u http_proxy -u https_proxy -u HTTP_PROXY -u HTTPS_PROXY mvn -B test
```

真实结果：

```
[INFO] Tests run: 13, Failures: 0, Errors: 0, Skipped: 0
[INFO] BUILD SUCCESS
```

## 六、运行截图

### 01-workbench.png

![](screenshots/01-workbench.png)

- 顶部 5 个 KPI：订单总数 4、待支付 1、待发货 2、已签收 1、异常 1（交易额 ¥11317.00）
- 左侧订单列表带状态徽章：待支付 / 待发货 / 已签收 / 待发货（异常单）；异常行标红"异常"
- 右侧 8 步流程条：前 5 步绿色完成，第 6 步"发货出库"红色（失败），第 7、8 步灰色未走
- 补偿动作面板提示"承运商拒收：运单号冲突，库存已回滚"，并出现大额补偿人工审批卡（PENDING）
- 检查点时间线 7 条（#7 compensate 标红），审计日志 7 条含"发货失败并回滚库存 5ms"

### 02-shipped-compensated.png

![](screenshots/02-shipped-compensated.png)

- 审批通过后重新锁库（#9 reserve）→ 发货（#10 ship）→ 在途（#11 transit），8 步流程条只剩"签收结算"待走
- 物流卡片显示真实运单号 `SF1511612991`，支付流水 `PAY99999090`
- 幂等键区块列出 `SO20261208000418:PAY DONE` 与 `SO20261208000418:SHIP:B1 DONE`，证明两次发货只产生一个键、一个运单
- 补偿面板变成"无异常"，审计日志里保留完整的"转人工审批 → 批准补偿 → 补偿后重新锁库"链路
- KPI 从异常 1 变为异常 0，待发货从 2 降为 1

## 七、接口一览

| 方法 | 路径 | 说明 |
|---|---|---|
| GET | `/api/dashboard` | KPI 汇总（待支付/待发货/已签收/异常/交易额） |
| GET | `/api/orders` | 订单列表（含 overdue 标记） |
| GET | `/api/orders/{id}` | 订单详情 + 检查点 + 已完成步骤 + 审计 + 幂等键 |
| POST | `/api/orders` | 创建订单 |
| POST | `/api/orders/{id}/advance` | 推进到下一个停点（风控/锁库/拣货/在途） |
| POST | `/api/orders/{id}/pay` | 支付（幂等，同单返回同一流水） |
| POST | `/api/orders/{id}/ship?fail=` | 发货（幂等；`fail=true` 模拟承运商拒收） |
| POST | `/api/orders/{id}/deliver` | 签收 + 结算关单 |
| POST | `/api/orders/{id}/release-stock` | 手动释放预留库存 |
| POST | `/api/orders/{id}/retry-ship` | 异常单重试发货 |
| POST | `/api/orders/{id}/cancel` | 取消并归还库存 |
| POST | `/api/orders/{id}/crash` | 模拟强杀（丢弃内存上下文） |
| POST | `/api/orders/{id}/resume` | 从检查点恢复并续跑 |
| POST | `/api/scan-timeouts` | 手动触发超时扫描 |
| GET | `/api/approvals` | 审批队列（含已决记录） |
| POST | `/api/approvals/{id}/approve` | 批准补偿并重试发货（重复决策抛异常） |
| POST | `/api/approvals/{id}/reject` | 驳回并取消订单 |
| POST | `/api/seed` | 造 4 张演示单 |
| POST | `/api/reset` | 清空演示数据 |

## 八、实测数据

| 指标 | 实测值 | 来源 |
|---|---|---|
| 单元测试 | 13 项全绿（1.6s） | `Tests run: 13, Failures: 0, Errors: 0` |
| 启动耗时 | 4.47 秒 | 启动日志 `Started OrderFlowApplication in 4.47 seconds` |
| 单张订单检查点 | 11 条（含 compensate / approval / reserve 重锁） | 截图 02 时间线 |
| 发货幂等命中 | 2 次调用 → 1 个运单 / 1 条 ship 检查点 | `duplicated: true` 两次，运单 `SF1511612991` |
| 支付幂等 | 2 次调用 → 1 个支付流水 | 幂等键仅 `:PAY` 一条 DONE |
| 超时自动释放 | 启动后 90s 扫描释放 1 单 | 启动日志 `自动取消并释放库存 1 单` |
| 大额补偿审批阈值 | ¥5000（¥8990 的单触发审批） | `app.compensation-approval-cents=500000` |

## 九、与原版/理想方案的差距

- 检查点存在本地 JSONL 而非 Postgres/Redis，单机演示够用，多实例部署需要换成共享存储并加分布式锁。
- 幂等账本是内存 + 全量重写 JSON，条目上万后会有性能问题，生产应换 Redis/KV + TTL。
- 库存与支付都是本地模拟，没有真正的分布式事务；跨系统一致性依赖补偿而非 TCC。
- 超时扫描是全量遍历，生产应按超时时间建索引/延迟队列。

## 十、许可

MIT
