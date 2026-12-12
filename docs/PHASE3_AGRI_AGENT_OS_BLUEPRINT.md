# 阶段三完整实施蓝图：花生 Agri-Agent OS（多智能体协同与空间决策中枢）

> **基线状态**：阶段一（模块 1–6 全链路闭环 + Calm Botanical UI）与阶段二（农艺雷达 + 沙盘演练 + 125 天全季故事线 + 经营台账 + `Peanut-SCYR v2` 动态估产/反事实仿真 + `Peanut-SDNet` 视觉架构与 LAAS 无盲区切片）均已完成并推送至 `origin/dev`（commit `2ed9f82`，Flyway 基线 `V21`）。
>
> **阶段三目标**：在不新增任何顶层侧边栏菜单、不破坏现有冷静克制视觉体系的前提下，将平台从“人找页面点菜单”升级为 **“以地图为主画布、具备 `1+4` 多智能体大脑、支持多模态发图/语音快记/全基地排班/主动哨兵/长期记忆与 L1–L3 安全审批闭环的 Agri-Agent OS”**。

---

## 1. 总体架构与零幻觉设计原则

### 1.1 分层架构（确定性底座 + 双模大模型）

```mermaid
flowchart TB
    subgraph UI["前端空间交互层 (Vue 3 · Calm Botanical Precision)"]
        Brief["冷静主动晨报浮卡<br/>(MapView · 仅高风险浮出)"]
        CmdBar["全局空间指令栏 Ctrl+K<br/>(文本 / 语音 / 发图 / 地图联动)"]
        Drawer["Agri-Agent 决策抽屉<br/>(策略偏置 · 专家推演链路 · 7日What-If · 审批执行卡)"]
        AuditUI["季末 Agent 价值审计 & 地块记忆<br/>(内嵌于经营台账 / 故事线 / 地块详情)"]
    end

    subgraph Java["Spring Boot 智能体编排中枢 (com.peanut.module.agent)"]
        Orch["CoordinatorAgent (总控与冲突仲裁)"]
        Scout["ScoutAgent<br/>感知与隐性胁迫"]
        Agro["AgronomistAgent<br/>雷达+RAG+安全否决权"]
        Ops["OperationsAgent<br/>设备/处方/水肥称料"]
        Econ["EconomistAgent<br/>SCYR v2 仿真+全局运筹"]
        Watch["WatchdogService<br/>自然语言主动哨兵"]
        Mem["FieldMemoryService<br/>长期记忆与习惯学习"]
        Audit["AgentActionService<br/>L1/L2/L3 审批执行与审计"]
    end

    subgraph AI["FastAPI AI 服务 (ai-service)"]
        LLM["双模 LLM 路由<br/>OpenAI兼容云端(主力) ⇄ Ollama(离线兜底)"]
        RAG["pgvector 农技知识库检索"]
        Vision["Peanut-SDNet + LAAS 病斑检测"]
    end

    subgraph Core["既有确定性业务底座 (零重复造轮子)"]
        FieldCore["FieldOverview / Weather / DemoScenario"]
        YieldCore["PeanutYieldService (SCYR v2 simulateAction)"]
        RadarCore["PeanutAgronomyRadar / IrrigationAgronomyGuard"]
        ExecCore["IrrigationCommands / PrescriptionService / FarmEventService"]
    end

    UI <--> Java
    Orch --> Scout & Agro & Ops & Econ
    Java <--> AI
    Scout --> FieldCore & Vision
    Agro --> RadarCore & RAG
    Ops --> ExecCore
    Econ --> YieldCore
    Audit --> ExecCore & Mem
    Watch --> FieldCore & YieldCore
```

### 1.2 四条不可妥协的工程红线
1. **数字与安全零幻觉**：产量预测、收购均价、7 日可挽回损失、ROI、水溶肥称料 kg、农学红线拦截、设备状态**全部由 Java/Python 确定性引擎计算**；大模型只负责**语义解析（意图/槽位/哨兵/农事拆解）**与**基于结构化证据的流式解释仲裁**。
2. **农业操作 L1 / L2 / L3 三级权限边界**：
   - **L1 全自动**：只读巡检、多专家诊断、What-If 仿真、预算排班、地图聚焦与图层切换（所有角色含 `VIEWER` 可用）。
   - **L2 一键草稿/记账**：生成变量处方草稿、写入农事记录/巡田提醒、保存哨兵规则（需 `OPERATOR`/`ADMIN` 或本地免登录预览模式，卡片点击确认入库）。
   - **L3 强审批执行**：下发水肥控制器指令、正式发布处方、人工强行覆盖农学安全否决（必须二次确认 + 完整落盘 `agent_action_audit`）。
3. **沙盘全局联动**：所有 Agent 工具（感知、雷达、估产、哨兵、晨报、全基地排班）自动感知 `DemoScenarioService`（`live`、`flowering_drought`、`pod_rain_lodging`、`filling_aflatoxin_harvest`），切沙盘后无需造假数据即可演示真实冲突仲裁与红线否决。
4. **UI 零臃肿约束**：严格遵循 [UI_UX_DATA_RULES.md](file:///d:/Peanut/peanut-platform/docs/UI_UX_DATA_RULES.md) —— 不新增顶层导航项，单格只放单指标，单位规范（`/亩`、`kg/亩`、`元/kg`、`m³/亩`），零值降噪显示，所有弹窗居中 `580–680px`。

---

## 2. 数据库设计（Flyway `V22__agent_os_core.sql`）

> 严格采用增量迁移，**绝不修改已执行的 `V1`–`V21`**。

| 表名 | 核心字段 | 用途 |
|---|---|---|
| `agent_session` | `id`, `field_id`, `strategy_mode` (`BALANCED` / `COST_SAVER` / `ECO_GREEN`), `title`, `created_by`, `created_at`, `updated_at` | 会话元数据与种植户策略偏置持久化 |
| `agent_turn` | `id`, `session_id`, `field_id`, `scenario_key`, `user_message`, `image_ref`, `input_modality` (`TEXT`/`VOICE`/`IMAGE`), `intent`, `strategy_mode`, `trace_json`, `what_if_json`, `fleet_plan_json`, `spatial_directive_json`, `citations_json`, `answer_markdown`, `llm_provider`, `llm_model`, `latency_ms`, `created_at` | 完整结构化对话轮次，支撑刷新恢复、专家链路回放与论文实验统计 |
| `agent_action_audit` | `id`, `turn_id`, `field_id`, `scenario_key`, `action_type` (`IRRIGATION_TASK` / `PRESCRIPTION_DRAFT` / `FARM_EVENT_BATCH` / `WATCHDOG_CREATE`), `safety_level` (`L2` / `L3`), `status` (`PENDING` / `APPROVED` / `MODIFIED_APPROVED` / `REJECTED` / `VETOED_BLOCKED` / `EXECUTED` / `FAILED`), `veto_reason`, `proposed_payload_json`, `final_payload_json`, `expected_gain_yuan_per_mu`, `expected_water_save_pct`, `linked_entity_type`, `linked_entity_id`, `operator_name`, `decided_at`, `executed_at`, `reflection_json` | L2/L3 审批审计、用户修改偏好提取源、季末价值审计数据底座 |
| `agent_field_memory` | `id`, `field_id`, `memory_type` (`PREFERENCE` / `PESTICIDE_INTERVAL` / `HARDWARE_NOTE` / `AGRONOMY_NOTE` / `OUTCOME_REVIEW`), `title`, `content`, `structured_json`, `source` (`EXPLICIT` / `LEARNED_FROM_EDIT` / `AUTO_EVENT` / `REFLECTION`), `active`, `expires_at`, `created_at`, `updated_at` | 地块长期记忆本（安全间隔期倒计时、设备防堵提醒、习惯偏好、药后复盘） |
| `agent_watchdog_rule` | `id`, `field_id` (可空表示全基地), `name`, `natural_text`, `condition_json`, `action_template_json`, `enabled`, `cooldown_hours`, `last_triggered_at`, `created_at` | “一句话设哨兵”的结构化规则存储 |
| `agent_watchdog_event` | `id`, `rule_id`, `field_id`, `scenario_key`, `snapshot_json`, `action_audit_id`, `acknowledged`, `triggered_at` | 哨兵触发记录与自动起草的待审批单关联 |

---

## 3. 双模 LLM 底座配置（`ai-service` + `docker-compose.yml`）

在 `ai-service/agent/llm_provider.py` 实现统一适配层，并在 `.env` / `docker-compose.yml` 暴露以下可选环境变量：

```env
# 云端主力（推荐：DeepSeek / 阿里云百炼 Qwen-Plus / SiliconFlow 任意 OpenAI 兼容端点）
LLM_PROVIDER=auto                 # auto | openai_compat | ollama
LLM_API_BASE=https://api.deepseek.com/v1
LLM_API_KEY=                      # 留空时 auto 模式自动无缝降级到本地 Ollama
LLM_MODEL=deepseek-chat
LLM_TIMEOUT_SECONDS=25

# 本地离线兜底（已有容器直接复用）
OLLAMA_HOST=http://ollama:11434
OLLAMA_MODEL=qwen2:7b             # 可选换装 qwen2.5:3b 提速 5x
```

- **`ai-service` 新增端点（挂载于 `/agent/*`）**：
  - `GET /agent/llm-status`：返回当前生效引擎（云端/本地）、模型名、连通性状态。
  - `POST /agent/parse-intent`：将自然语言（含语音转写文本）解析为标准化 JSON（意图分类、目标地块名、预算/泵时约束、农事快记条目数组、哨兵条件结构）；无外网或小模型超时时自动走确定性中文正则规则兜底，确保 **100% 不报错**。
  - `POST /agent/synthesize-stream`：接收 Java 编排器产出的完整确定性证据包（4 专家结论、冲突仲裁点、What-If 数值、RAG 文献片段、地块记忆），**只做 1 次流式生成**（SSE），输出简洁农艺结论与引用标注 `【资料N】`。

---

## 4. 四阶段渐进落地路线（步步闭环、每阶段浏览器实测）

为确保代码高内聚、零回归，将阶段三拆为 **4 个干净可独立验收的迭代**：

---

### 阶段 3.1：智能体大脑与双模底座（`1+4` 协同 + 冲突仲裁 + 策略偏置 + 7日 What-If）

**目标**：把现有单轮 RAG 副驾驶升级为真正的多智能体农艺决策引擎，能调真数据、能算 7 天损益、能仲裁农学冲突、能切 3 种种植风格，并打通云端/本地双模 LLM。

1. **数据库与配置**
   - 新增 `V22__agent_os_core.sql`（一次性建齐 6 张核心表，后续 3.2–3.4 不再反复改表）。
   - 更新 `docker-compose.yml` 与 `.env.example` 透传 `LLM_*` 变量。
2. **`ai-service/agent/`**
   - `llm_provider.py`：OpenAI 兼容 SSE 流式客户端 + Ollama 自动降级 + 超时保护。
   - `api.py`：提供 `/agent/llm-status`、`/agent/parse-intent`、`/agent/synthesize-stream`。
3. **后端 `com.peanut.module.agent/`**
   - `AgentStrategyMode.java`：`BALANCED`（稳健保产）、`COST_SAVER`（精打细算 ROI≥4.0 门槛）、`ECO_GREEN`（绿色减药控氮增钙优先）。
   - 4 个专家组件：
     - `ScoutAgent`：聚合 `FieldOverview` + `FieldWeather` + `AlertEngine` + `PestWorkbench` 最新识别，标注数据来源（实测/模拟/演练）并识别“高 NDVI 但病斑早发”等隐性胁迫。
     - `AgronomistAgent`：调用 `PeanutAgronomyRadar` + 本地 RAG 检索 + `IrrigationAgronomyGuard`，执行**农学红线校验与一票否决权（Safety Veto）**（例如饱果末期黄曲霉高风险拦截满灌、48h 暴雨拦截常规灌水、施药安全间隔期拦截重复用药）。
     - `OperationsAgent`：检查水肥控制器状态、计算水溶肥防堵称料 kg、校核飞防风速/降水窗口，组装标准行动草稿。
     - `EconomistAgent`：调用 `PeanutYieldService.simulate()` 生成“继续观察 vs 推荐方案 vs 替代方案”的 7 天反事实损益对比，并支持**带亩预算上限（如 ≤60 元/亩）的多方案对比矩阵**。
   - `CoordinatorAgent` & `AgriAgentOrchestrator`：调度 4 专家、检测并仲裁专家意见冲突（如 `Scout报旱` vs `Agronomist防暴雨积水` -> 仲裁出“减量 40% 速补 + 叶面补钙 + 清沟提醒”），产出结构化事件流（SSE：`trace` -> `what_if` -> `actions` -> `token` -> `done`）。
   - `AgentController`：`POST /api/agent/chat/stream`、`GET /api/agent/sessions`、`GET /api/agent/status`。
4. **前端升级**
   - 升级 [CopilotConversation.vue](file:///d:/Peanut/peanut-platform/frontend/src/components/CopilotConversation.vue) 为 `Agri-Agent` 决策抽屉：
     - 顶部轻胶囊：`策略偏置切换（稳健保产 / 精打细算 / 绿色减药）` + 诚实引擎标识（`云端模型` / `本地 Ollama`）。
     - `AgentTraceAccordion.vue`：默认收起一行摘要（如 `4 位专家协同 · 仲裁 1 项冲突 · 1.8s`），展开显示每个专家的真实调用指标与意见分歧。
     - `AgentWhatIfCard.vue`：直观展示 7 日反事实损益对比（单格单指标：预计产量 `kg/亩`、收购均价 `元/kg`、7日可挽回损失 `元/亩`、投入成本 `元/亩`、边际 ROI）及多方案横向比选表。
5. **阶段 3.1 验收标准**
   - 4 个沙盘场景下提问同一问题，输出完全不同且精准的 4 专家链路、冲突仲裁与 `Peanut-SCYR v2` 7 日损益卡；
   - 切换 3 种策略偏置，方案阈值与推荐强度可观测变化；
   - 故意在`饱果黄曲霉抢收`沙盘下令“立刻大水浇透”，成功触发红线否决并自动改推控水抢收方案；
   - 断网/无云端 Key 时平滑降级本地模型，数字 0 偏差、0 报错。

---

### 阶段 3.2：手脚闭环、多模态发图、语音快记与空间联动（核心交互突破）

**目标**：让 Agent 真正“看得见图、听得懂话、管得了地图、落得下真工单”。

1. **L2 / L3 可交互审批执行卡（Generative UI）**
   - 后端 `AgentActionService` + `POST /api/agent/actions/{id}/approve` & `/reject`：
     - `IRRIGATION_TASK`（L3）：支持在卡内微调灌水量 `m³/亩`、时长、水溶肥配比；确认后真实调用水肥服务创建任务（自动处理模拟/真实设备，记录 `agent_action_audit`），并刷新水肥页与故事线。
     - `PRESCRIPTION_DRAFT`（L2）：确认后真实生成变量处方草稿，返回直达处方工作室的深链接。
     - `FARM_EVENT_BATCH`（L2）：支持一次确认批量写入多条农事记录（施药/清沟/施肥/采收），自动同步更新经营台账亩成本，并在涉及施药时自动写入 `agent_field_memory` 的**安全间隔期倒计时**。
     - `VETOED_BLOCKED` 卡片：高危请求默认锁定派发按钮，展示清晰农学红线原因与推荐替代方案卡。
   - 前端 `AgentActionCard.vue`：直接在对话流中渲染可编辑参数卡 + `批准执行` / `仅存草稿` / `驳回` + 执行后状态回执（带跳转到对应台账/工单链接）。
2. **多模态“发图即闭环”（Vision-to-Action）**
   - 在 Agent 输入区与指令栏增加图片上传/拖拽/粘贴入口；
   - `POST /api/agent/vision-diagnose`：调用现有 `PestScanService`（`Peanut-SDNet` + LAAS 切片）完成检测与落库 -> 返回带标注框图片 URL 与病斑列表 -> 自动喂给 `AgronomistAgent`（核对地块记忆防抗性轮换）+ `EconomistAgent`（算 7 日减产损失）-> 在对话中直接输出**《视觉诊断卡 + 植保处方/施药草稿卡》**。
3. **泥手“语音随手记农事”**
   - 新增前端 composable `useVoiceInput.js`（基于浏览器原生 `SpeechRecognition`，`zh-CN`，不支持浏览器时优雅降级隐藏按钮并提示文字输入）；
   - 输入/说出如 *“刚给东区3号田打完 2 桶吡唑醚菌酯花了 180 块，顺便清了西边排水沟”* -> 解析出两条结构化农事确认卡，一键入账并更新记忆。
4. **全局悬浮空间指令栏（`Ctrl+K`）+ 地图双向联动**
   - 新增 `SpatialCommandBar.vue`：在地图页底部居中轻悬浮（冷静磨砂玻璃风格，不遮挡地图主体），任意页面按 `Ctrl+K` 唤出；支持文本 + 麦克风语音 + 传图按钮；
   - Agent 响应携带 `spatialDirective`（`flyToFieldId`、`switchLayer`、`highlightZones`、`priorityPins`），通过全局事件/Store 驱动 [MapView.vue](file:///d:/Peanut/peanut-platform/frontend/src/views/MapView.vue) 平滑飞向地块、自动高亮网格与图层。
5. **阶段 3.2 验收标准**
   - 对话批准水肥/处方/农事卡后，刷新对应模块与 125 天全季故事线均出现真实落库记录；
   - 拖入一张花生叶斑病图片，10 秒内完成检测回显 -> 7日损益估算 -> 弹出植保草稿卡；
   - 口语一句话拆出 2 条农事记录并一键入账、自动更新经营台账成本；
   - 在地图页用 `Ctrl+K` 提问，地图同步飞到目标地块并高亮对应信息；`VIEWER` 角色尝试批准 L2/L3 被严格拦截返回 `403`。

---

### 阶段 3.3：全基地运筹排班 + 自然语言主动哨兵

**目标**：从“管单块地”升维到“管整片基地”，从“被动问答”升维到“按规则主动值守”。

1. **全基地预算 / 水泵工时运筹排班（`FleetSchedulerEngine.java`）**
   - 触发示例：*“这周全基地只有 2000 元预算，先救哪块地？”* 或 *“今天水泵最多开 6 小时，帮我排一下全基地灌溉优先级”*；
   - 算法内核：并行对所有地块运行 `PeanutYieldService` 获取各块地的可选干预措施、单位投入成本、泵时消耗及 7 日可挽回产值，执行**带资源约束的价值密度排序 / 0-1 背包求解**，输出全局总挽回产值最大化的作业排程；
   - 前端 `AgentFleetScheduleCard.vue`：展示 `① ② ③` 优先级排程表（每块地分配预算/工时、推荐动作、挽回产值、暂缓原因）+ 一键批量生成草稿单；同时通过 `spatialDirective.priorityPins` 在 [MapView.vue](file:///d:/Peanut/peanut-platform/frontend/src/views/MapView.vue) 上为各地块挂出清晰序号徽标。
2. **“一句话设哨兵”（`WatchdogService.java`）**
   - 用户说：*“盯着东区3号田：花针期土壤含水量低于 16% 且未来 12 小时没雨，就自动起草补钙滴灌单发给我审”*；
   - 后端解析并生成一条 L2 `WATCHDOG_CREATE` 确认卡，确认后存入 `agent_watchdog_rule`；
   - 评估触发时机：① 后台定时轻巡检；② 遥测数据写入后；③ **切换演练沙盘时立即重评**（方便答辩现场一键切到`花针期旱涝`演示哨兵秒触发！）；
   - 命中规则后自动生成一条 `PENDING` 状态的 `agent_action_audit` 审批单与 `agent_watchdog_event`，在 Agent 抽屉顶部以可开关的轻胶囊集中管理（启用/暂停/删除/查看触发历史）。
3. **阶段 3.3 验收标准**
   - 输入预算或泵时约束后，返回数学自洽的全基地优先级排程并在地图亮出 `① ② ③` 标号；
   - 用一句话新建哨兵规则 -> 切换到对应异常沙盘 -> 哨兵自动命中并弹出预填好的待审批执行卡，点批准即可落库。

---

### 阶段 3.4：冷静主动晨报、长期记忆与季末价值审计（终极闭环与论文收官）

**目标**：让系统拥有“主动巡检意识 + 越用越懂你的记忆 + 可量化的季末成绩单”。

1. **冷静主动晨报浮卡（`ProactiveBriefingCard.vue`）**
   - 后端 `GET /api/agent/briefing`：扫描全基地地块（融合 `PeanutAgronomyRadar` + `PeanutYieldService` + 未读 `WatchdogEvent`），仅筛选存在真实风险的地块，按 **7 日可挽回损失（元/亩）降序** 返回最多 Top 3；
   - 前端展示于 [MapView.vue](file:///d:/Peanut/peanut-platform/frontend/src/views/MapView.vue) 右上角适当位置（不遮挡地图工具条与地块标签）：
     - 无高风险：收起成一颗安静的绿点胶囊（`全基地农情平稳`）；
     - 有风险：展开为 1 张克制的晨报卡（显示最急迫地块的隐患、7日预计损失与一键 `召专家出方案` 按钮，支持手动折叠免打扰）。
2. **地块长期记忆与隐式习惯学习（`FieldMemoryService.java`）**
   - 4 条记忆自动汇入 `agent_field_memory`：
     1. **用户主动嘱咐**（如 *“记住东区3号田西头地势低洼爱积水”*）；
     2. **农事施药自动记账**（写入 `PESTICIDE_INTERVAL` 安全间隔期倒计时，到期前 `AgronomistAgent` 自动提醒轮换药剂）；
     3. **审批微调隐式学习**：当用户连续 `≥2` 次在审批卡上把灌水或施肥量向同一方向调整（如均下调 15%–25%），自动沉淀一条可查看、可关闭的 `PREFERENCE` 记忆（*“负责人偏好减量约 20% 滴灌”*），下次起草工单自动按偏好预填；
     4. **作业后自动复盘（Outcome Reflection）**：对比工单执行后实测墒情/长势变化与当时 What-If 预期，写入一条简洁复盘结论。
   - 在地块详情与 Agent 抽屉头部提供轻量的 `地块记忆 (N)` 弹层，用户随时可新增、停用或删除任意一条记忆，完全透明可控。
3. **季末 Agent 价值审计与反事实复盘（`AgentValueAuditService.java`）**
   - 后端 `GET /api/agent/value-audit?fieldId=...`：汇总 `agent_action_audit` 与 `PeanutYieldService` 基线数据，统计：
     - 本季 Agent 建议总次数、采纳/微调采纳/驳回次数、**高危安全红线拦截次数**；
     - 累计预估挽回产值（`元/亩`）与节水估算（`%`）；
     - 每次关键介入的“采纳实绩 vs 未介入基线”时间线对照。
   - 前端内嵌至现有 `FieldEconomicsPanel.vue`（一张清爽的总结横条 + 展开明晰弹窗）及 `SeasonStoryboardDrawer.vue`（时间线中标记 `Agent 协同 / 安全拦截` 徽章），不另开冗余页面。
4. **阶段 3.4 验收标准**
   - 切换不同沙盘，主动晨报按 7 日可挽回损失准确排序并可一键拉起处置；
   - 连续两次下调灌溉审批卡用量后，记忆本自动沉淀习惯，第三次起草工单参数按偏好自动收敛；
   - 施药快记后，再次询问同病害用药时，农艺专家自动引用安全间隔期与抗性轮换提醒；
   - 经营台账与故事线清晰呈现季末 Agent 价值审计成绩单，全站浏览器实测 0 控制台报错、0 HTTP 异常。

---

## 5. 全阶段接口清单速览

| 所属迭代 | 方法与路径 | 功能 |
|---|---|---|
| 3.1 | `GET /api/agent/status` | 查询双模 LLM 状态（云端/本地）、当前可用工具与策略列表 |
| 3.1 | `POST /api/agent/chat/stream` | `1+4` 多智能体协同流式决策（SSE：`trace`/`what_if`/`fleet_plan`/`actions`/`spatial`/`token`/`done`） |
| 3.1 | `GET /api/agent/sessions` & `/{id}/turns` | 会话与历史轮次查询 |
| 3.2 | `POST /api/agent/vision-diagnose` | 发图即闭环（`Peanut-SDNet` 检测 + 农艺/记忆核查 + 损益 + 处方草稿卡） |
| 3.2 | `POST /api/agent/actions/{id}/approve` | L2/L3 审批通过（支持传用户修改后的 `finalPayload`）并真实落库执行 |
| 3.2 | `POST /api/agent/actions/{id}/reject` | 驳回建议并记录原因 |
| 3.3 | `GET/POST/PATCH/DELETE /api/agent/watchdogs` | 自然语言主动哨兵规则的查询、创建、启停与删除 |
| 3.3 | `POST /api/agent/watchdogs/evaluate` | 手动或沙盘切换触发哨兵即时评估 |
| 3.4 | `GET /api/agent/briefing` | 全基地冷静主动晨报（按 7 日可挽回损失排序） |
| 3.4 | `GET/POST/DELETE /api/agent/fields/{id}/memories` | 地块长期记忆查询、手动录入与停用删除 |
| 3.4 | `GET /api/agent/value-audit` | 单地块/全基地季末 Agent 介入价值审计与反事实复盘 |

---

## 6. 答辩演示 5 分钟黄金动线（全部落完后的效果）

1. **打开农田一张图（0:00–0:45）**：右上角**冷静主动晨报**浮出最高风险地块（切到`花针期旱涝`沙盘），点一下自动拉起 `1+4` 专家协同，地图自动聚焦地块，展示折叠式专家推演与 `Peanut-SCYR v2` 7 日损益卡。
2. **演示多模态发图 + 语音快记（0:45–2:00）**：按 `Ctrl+K` 唤出底部空间指令栏，拖入一张花生叶斑病照片直接出带框诊断与植保处方卡；点麦克风口述农事记录，一键入账并触发安全间隔期记忆。
3. **演示安全红线一票否决（2:00–3:00）**：切到`饱果黄曲霉抢收`沙盘，故意下令“立刻大水浇透”，农艺 Agent 当场拦截红线并给出控水抢收替代卡。
4. **演示全基地运筹排班 + 一句话设哨兵（3:00–4:15）**：问“2000 元预算先救哪块地”，地图亮出 `① ② ③` 优先级徽标；一句话定下低墒情哨兵，切沙盘演示主动唤醒递单。
5. **展示长期记忆与季末价值审计（4:15–5:00）**：打开经营台账与 125 天全季故事线，展示本季 Agent 采纳次数、高危拦截数、累计挽回产值与节水成绩单——完整收官。
