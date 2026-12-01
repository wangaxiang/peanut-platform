# 花生种植精准服务平台

当前提供农田管理、智能巡田、NDVI 影像分析、土壤监测、知识库管理、智能问答和生长周报。

## 阶段 0.5 登录和迁移

本机运行库已从 Flyway V9 升级至 V10，入口为 `http://localhost:3000`。验证升级及账号引导时请使用隔离实例。将 `JWT_SECRET` 设置为至少 32 字节的高熵随机值，并通过受保护的部署环境注入。首次引导可设置 `AUTH_BOOTSTRAP_ADMIN_USERNAME`（默认 `admin`）及 12–72 UTF-8 字节的 `AUTH_BOOTSTRAP_ADMIN_PASSWORD`。引导完成后移除该密码环境变量。代理终止 HTTPS 的部署设置 `AUTH_SECURE_COOKIE=true`。

无签名密钥时仍可使用本机兼容预览。`IOT_LEGACY_TOKENS=false` 关闭静态 IoT 令牌。范围受限的账户可以访问许可地块的农田、问答、周报与 IoT 数据；未迁移到地块级授权的传统巡田写入和影像入口由管理员使用。现有 A–E 回归使用隔离环境和静态 IoT 测试令牌。

## 本地启动

需要 Docker Engine 24+、Docker Compose v2、至少 8 GB 内存，以及用于容器镜像和模型的可用磁盘空间。首次构建需要联网。

```sh
docker compose up -d
docker compose ps
```

Compose 默认使用本地开发配置，公开端口仅绑定到本机。可复制 `.env.example` 为 `.env` 后覆盖默认值。`VITE_TIANDITU_TOKEN` 是浏览器端地图配置，修改后执行 `docker compose up -d --build frontend`。OSS 密钥、通知 Token 和管理密钥均通过后端环境配置。

首次使用问答时拉取 Qwen2 7B，并打开网页上传资料。BGE-M3 在第一次需要向量时下载，两个模型随后都保存在 Docker 数据卷里。

```sh
docker compose exec ollama ollama pull qwen2:7b
```

已下载模型的机器可设置 `RAG_WARM_UP=true`，让 AI 服务在接受请求前加载模型。使用 NVIDIA GPU 的机器可在本地 Compose 覆盖文件中为 `ollama` 添加 `gpus: all`。

## 服务入口

| 服务 | 地址 |
| --- | --- |
| 前端 | http://localhost:3000 |
| 后端健康检查 | http://localhost:8080/actuator/health |
| AI 接口文档 | http://localhost:8001/docs |
| PostgreSQL / PostGIS / pgvector | `localhost:5432`，数据库 `peanut` |
| InfluxDB | http://localhost:8086 |
| EMQX MQTT / 控制台 | `localhost:1883` / http://localhost:18083 |
| RabbitMQ AMQP / 控制台 | `localhost:5672` / http://localhost:15672 |

## 智能巡田与土壤监测

在「设备管理」通过五步向导登记无人机、机库、巡田传感器、气象站、虫情灯、孢子捕捉器、叶面传感器或管理员创建的设备类型。支持指标配置、设备分组、CSV 导入预览及导出。巡田传感器必选地块，无人机可关联同地块或共享机库。详情页显示电量、位置、故障、最近上报及维护历史。设备支持停用、维护中和逻辑退役，退役会保留历史。真实无人机默认 90 秒、真实机库与巡田传感器默认 180 秒未上报判为离线；可通过原有 `PATROL_*_OFFLINE_SECONDS` 环境变量调整。

在「模拟设备实验室」用模板创建土壤多参数、气象或其他模拟设备，为其选择地块、配置采样间隔和场景。启动后由后端统一校验并写入 InfluxDB，可查看设备最新值、最近采样和运行事件。暂停或停止期间保留历史。模拟设备不能用于真实飞行任务。设备列表和详情页均显示模拟来源。

设备页右上角的「访问权限」接受 `IOT_ADMIN_TOKEN`、`IOT_OPERATOR_TOKEN` 或 `IOT_VIEWER_TOKEN`。管理员可管理类型、批量导入、退役及控制模拟器。操作员和查看者的地块范围通过 `IOT_OPERATOR_FIELDS` 和 `IOT_VIEWER_FIELDS` 配置，值为逗号分隔的数字地块 ID。默认 Compose 绑定本机并允许匿名只读，远程部署应设置 `IOT_ANONYMOUS_READ=false`，通过认证接入。可通过 Compose 额外的 `--env-file` 传入本地私有文件，应用权限后在当前页面会话中生效。

在「巡田任务」选择地块和已登记、启用且在线的无人机，填写由 GeoJSON Point 要素组成的航线。执行计划支持单次日期、周期 cron 和仅手动执行。选定自动起降时，关联机库也须启用且在线。

无人机和机库分别发布到 `drone/{device_sn}/status`、`dock/{device_sn}/status`。无人机完成作业后上报 `{"flightId":201,"phase":"done"}`。可在「飞行记录」上传多光谱 GeoTIFF（最多 20 MiB），也可在完成回报中附带共享影像目录内的 `rawImagePath`。红光、近红外波段默认用 3 和 4，可在无人机的设备能力里设置 `redBand` 和 `nirBand`。原始影像和生成结果保存在 `patrol-data` 数据卷。

「传感器监测」可查看实时读数，并按来源、设备、地块、指标和时间筛选历史。最多对比五台设备或五个地块。曲线按单位分图，参考上下限来自指标字典，可用按钮或拖动缩放。数据表和 CSV 使用当前查询的聚合粒度。自定义时间使用北京时间，最多 31 天。

新设备使用 QoS 1 发布到 `iot/{device_sn}/telemetry` 或 `iot/{device_sn}/status`。登记真实设备并轮换一次应用凭证，安全地配置到设备或厂商网关：

```json
{"messageId":"weather-42","bootId":"boot-1","sequence":42,"metrics":{"air_temp_c":24.5},"units":{"air_temp_c":"°C"},"credential":"<设备应用凭证>"}
```

设备可选填 ISO 8601 时间戳及逐指标质量码。状态主题支持 `online` 布尔值和可选指标。标准接入只信任登记台账提供的地块、类型和接入来源。生产环境需在 EMQX 配置 TLS 和用户认证，设备的 broker 用户名对应 SN，应用设备凭证与 broker 密码分开管理。为后端预留独立 `peanut-platform-backend` broker 账号，并按 [EMQX ACL 模板](infra/emqx.telemetry.acl.conf) 配置最小权限和旧设备的独立授权。当前 Compose 本机 broker 继续绑定回环地址。

旧巡田传感器可继续发 `sensor/{device_sn}/data`，例如 `{"battery":92,"metrics":{"soil_temp":24.5,"soil_moisture":42.1,"soil_n":85,"soil_p":32,"soil_k":120}}`，可带毫秒时间戳。统一服务同时维护旧 `soil_sensor` 和新 `device_telemetry`。旧百分比在新指标中标为「土壤湿度（旧协议）」。升级前只存在于旧 measurement 的历史仍可经「旧传感器趋势」和原 API 查看。在旧接口、旧消费者及历史回填切换前，保留该兼容写入。

## 告警中心

管理员在「告警中心 → 规则管理」按全部设备、设备类型或指定设备新增规则。可配置触发条件、恢复阈值、持续时间、冷却时间及级别。数值规则只使用有效的连续样本，卡死规则至少需要三个连续相同读数。离线按设备类型超时和采样间隔判定，模拟设备使用三个采样间隔。单独的遥测异常规则用于质量码异常。真实设备的状态消息可上报 `faultCode`、`faultMessage`，显式传入 `null` 清除故障。

「运行试算」可用最新读数或手填读数评估规则。规则保存启用后开始判定。同一设备与规则只保留一条未解决告警。恢复线用于自动解决并记录时间。管理员和有地块权限的操作员可确认、备注、解决和关闭。已处置记录仍可筛选查看。模拟器实验室内的「查看设备告警」直接打开该设备的匹配记录。

## 监测总览与设备运维

「巡田与物联网 → 监测总览」按地块、设备类型、来源查看设备状态、数据新鲜度、北京时间当日采样点和近期动态。点击统计卡片下钻到台账或告警，地图标记和列表指向同一设备。虚线标记落在地块参考位置。地图单次显示最多 500 台设备，完整台账支持分页。

设备详情分为概览、实时、历史、告警、维护、原始遥测、审计和连接配置。原始遥测从 V9 开始保存统一服务接收的报文标识、时间、来源、规范化指标及质量，凭证字段不会写入报文记录。此前的采样仍在历史曲线中。维护工单支持计划→进行中→已完成，开放工单可取消，完工须填写处理结果。负责人、优先级、截止时间及操作历史可在详情查看。

台账支持批量替换所选设备的标签和批量加入分组。CSV 导出包含配置、读数状态、维护时间和分组。导入预览按记录行展示错误，配置列可用于登记设备，运行状态取自后端。敏感配置在导出中脱敏。

在「巡田任务 → 访问权限」输入设备管理员令牌，然后打开「核对历史任务」。按原序列号、地块和飞行记录数量核对台账，确认实际执行任务的无人机后手动绑定。要求自动起降的任务还须确认关联机库在线。绑定写入设备审计，保留原序列号、飞行历史和任务启停状态。已启用的任务绑定后会按原计划执行。

管理员也可用 Bearer 令牌调用 `GET /api/patrol/tasks/legacy-bindings?fieldId=…&page=0&size=10`，并用 `PUT /api/patrol/tasks/{id}/drone` 提交 `{"droneDeviceId":21}`。

监测总览可进入农田地图的设备图层。从地图标记和传感器实时卡片可打开设备详情和历史曲线。告警详情可打开对应设备的告警页及告警触发时的地块。飞行记录和 NDVI 页面保留地块与设备链接。

## 验证与停止

设备台账验收使用单独的 `peanut-device-qa` Compose 项目。先完成常规镜像构建；测试覆盖文件使用支持 `!reset` 和 `!override` 的 Compose 版本。以下命令适用于 PowerShell，测试前将 `PLAYWRIGHT_MODULE` 指向本地安装的 `playwright-core`，将 `PEANUT_TEST_CHROMIUM` 指向 Chromium 或 Edge 的可执行文件。

```powershell
$qa = @('-p','peanut-device-qa','-f','docker-compose.yml','-f','infra/compose.patrol-qa.yml')
$env:IOT_ADMIN_TOKEN = 'qa-stage-a-admin'
$env:IOT_OPERATOR_TOKEN = 'qa-stage-a-operator'
$env:IOT_OPERATOR_FIELDS = '999999'
docker compose @qa up -d --no-build --wait backend ai-service frontend
$OutputEncoding = [System.Text.UTF8Encoding]::new($false)
Get-Content -Raw -Encoding UTF8 ai-service/tests/iot_stage_a_acceptance.py |
  docker compose @qa exec -T -e PEANUT_DISPOSABLE_PATROL_TEST=true -e PEANUT_PATROL_TEST_TOKEN=qa-stage-a-admin ai-service python -u -
Get-Content -Raw -Encoding UTF8 ai-service/tests/patrol_device_acceptance.py |
  docker compose @qa exec -T -e PEANUT_DISPOSABLE_PATROL_TEST=true -e PEANUT_PATROL_TEST_TOKEN=qa-stage-a-admin ai-service python -u -
Get-Content -Raw -Encoding UTF8 ai-service/tests/iot_stage_b_acceptance.py |
  docker compose @qa exec -T -e PEANUT_DISPOSABLE_PATROL_TEST=true -e PEANUT_PATROL_TEST_TOKEN=qa-stage-a-admin ai-service python -u -
Get-Content -Raw -Encoding UTF8 ai-service/tests/iot_stage_c_acceptance.py |
  docker compose @qa exec -T -e PEANUT_DISPOSABLE_PATROL_TEST=true -e PEANUT_PATROL_TEST_TOKEN=qa-stage-a-admin ai-service python -u -
Get-Content -Raw -Encoding UTF8 ai-service/tests/iot_stage_d_acceptance.py |
  docker compose @qa exec -T -e PEANUT_DISPOSABLE_PATROL_TEST=true -e PEANUT_PATROL_TEST_TOKEN=qa-stage-a-admin ai-service python -u -
Get-Content -Raw -Encoding UTF8 ai-service/tests/iot_stage_e_acceptance.py |
  docker compose @qa exec -T -e PEANUT_DISPOSABLE_PATROL_TEST=true -e PEANUT_PATROL_TEST_TOKEN=qa-stage-a-admin ai-service python -u -
$env:PEANUT_DISPOSABLE_PATROL_TEST = 'true'
$env:PEANUT_PATROL_TEST_URL = 'http://127.0.0.1:13000'
$env:PEANUT_PATROL_TEST_AI_CONTAINER = 'peanut-device-qa-ai-service-1'
$env:PEANUT_PATROL_TEST_TOKEN = 'qa-stage-a-admin'
node frontend/tests/iot-stage-a.cjs
node frontend/tests/iot-stage-b.cjs
node frontend/tests/iot-stage-c.cjs
node frontend/tests/iot-stage-d.cjs
node frontend/tests/iot-stage-e.cjs
node frontend/tests/patrol-device.cjs
docker compose @qa stop
```

后端单元测试在 `backend/` 执行 `mvn test`。NDVI 和 AI 知识库单元测试在 `ai-service/` 执行 `python -m unittest discover -s tests -v`。

```sh
docker compose ps
curl http://localhost:8080/actuator/health
curl http://localhost:8001/docs
docker compose down
```

PostgreSQL、模型、周报和其他服务的数据保存在命名数据卷中。`docker compose down` 保留卷，已有独立预览数据库可通过备份还原到 Compose 数据库，或通过本地 Compose 覆盖文件接管兼容的外部数据卷。
