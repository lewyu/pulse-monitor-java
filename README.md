# Pulse · Java 版（采集器 + Web 两层）

本机 / 多机服务状态监控：实时展示每个服务的 CPU、内存、线程、监听端口与连接积压，
按端口识别实例，指标超阈值时在页面内推送告警。

- **跨平台**：Windows 走 JNA 调系统 API，Linux 走 procfs，同一套 jar 自动选择采集实现。
- **两层可拆可合**：`pulse-web`（配置 + 告警 + 面板）与 `pulse-collector`（纯采集）可分开部署，
  也可 `--embedded` 单进程运行。
- **端口是一等公民**：`port:<主端口>` 是实例身份（粘性，跨重启稳定），backlog 与端口消失都能告警。
- **多主机**：多台采集器推同一个 Web，顶栏切换主机，告警与历史按主机隔离。

这是 Python 单文件版（`../pulse-monitor`）的 Java 重写版。

## 页面展示

Pulse 的页面围绕「先看整机与服务概览，再下钻到具体告警」设计：顶部集中展示 CPU、内存、磁盘和网络，
下方用服务列表呈现进程、端口实例与实时指标；告警记录支持按级别筛选、搜索、重复合并和展开详情。

### 服务列表

![服务列表](docs/images/service-list.png)

服务列表展示每个服务的 CPU、内存、监听端口、实例数、启动时间和账户，并支持按名称搜索及按系统进程、
仅监控、仅端口、业务线筛选。点击端口可展开该端口对应的实例，查看线程、PID、BACKLOG 等明细。

### 告警详情与故障定位

![告警详情](docs/images/alert-detail.png)

展开告警可查看首次与最近时间、重复次数、实际数值、阈值、主机和告警 Key；
还可以直接跳回服务列表，自动定位到对应服务。

### 阈值与推送配置

![阈值与推送设置](docs/images/settings.png)

「阈值与推送」窗口集中配置采集节奏、整机与服务阈值、实例统计口径、端口积压、监控名单和推送方式。
「告警记录保留条数」决定每台主机在内存中保留的最近事件数，保存后立即生效。

## 功能一览

| 能力 | 说明 |
| --- | --- |
| 进程级指标 | CPU（相对单核）、工作集 / RSS、线程数、启动时间、exe、启动命令、账户 |
| 整机指标 | CPU（含每核）、内存、交换、磁盘、网络累计与速率、运行时长、进程 / 线程总数 |
| 服务归组 | systemd unit → 容器 / K8s → 解释器 + 运行物 → exe → comm，五级身份 |
| 端口 | 监听端口列表、每端口 backlog、端口 → 进程反查、`SO_REUSEPORT` 共享端口合并 |
| 实例 | `port:<主端口>` 稳定身份，粘性绑定；实例级 CPU / 内存 / 积压阈值 |
| 告警 | 整机水位、服务 CPU / 内存、实例数、监听端口数、端口积压、端口消失、进程退出 / 重启 |
| 视图 | 搜索、仅监控 / 仅端口过滤、按业务线 / 端口分组折叠、端口标签高亮、CSV 导出 |
| 多主机 | 主机下拉、离线判定、离线前告警数、24 小时自动剔除幽灵主机 |
| 历史 | 每服务 / 每主机保留 180 个采样点，同时存合计与峰值 |
| 推送 | SSE 增量帧 + 浏览器系统通知；静音（定时 / 永久）期间抑制并记账 |

## 架构

```
       ┌──────────────────────────────┐                                  ┌──────────────────────────────┐
       │  pulse-collector             │      POST /api/ingest            │  pulse-web                   │
       │  - process / system metrics  │ ───────────────────────────────▶ │  - config: thresholds, watch │
       │  - listen ports + backlog    │                                  │  - alert engine (debounce)   │
       │  - service identity          │ ◀───── GET /api/config ───────── │  - 180-point history + SSE   │
       │  - local :8778 diagnostics   │        (every 15s)               │  - static panel (vanilla JS) │
       └──────────────────────────────┘                                  └──────────────┬───────────────┘
                    ▲                                                                  │ SSE
       Windows: JNA system APIs                                                        ▼
       Linux:   procfs                                                               browser
```

- 采集层只产「事实」：进程 / 整机指标、监听端口与 backlog、服务身份与端口实例聚合。
- Web 层只做「判断与呈现」：配置、告警、历史、SSE、静态面板。采集器每 15 秒拉一次 `/api/config`
  同步采样间隔与 `exclude`，重连不上就继续用旧值并持续重试。

拆分的收益：

- **采集器无状态**：不存配置、不算告警，可原样拷到任意机器；多台推同一个 Web 就是多主机监控；
- **Web 不碰系统 API**：可以跑在容器里，采集器留在宿主机（容器看不到宿主机进程）；
- **单一事实来源**：阈值、监控名单、静音只在 Web 层，改一次对所有采集器生效；
- **单机也能一个进程跑**：`--embedded` 让 Web 内嵌采集器，保持双击即用的体验。

## 快速开始

需要 **JDK 1.8+**（编译目标 Java 8，推荐 JDK 8）与 **Maven 3.9+**。

```bash
# 构建（生成两个可执行 fat jar）
mvn -DskipTests package

# 方式 A：单进程（最省事）
java -jar pulse-web/target/pulse-web.jar --embedded --open
#   Windows 也可以直接双击 start-web.cmd

# 方式 B：两层分离（推荐服务器 / 多主机）
java -jar pulse-web/target/pulse-web.jar --port 8777
java -jar pulse-collector/target/pulse-collector.jar --push-to http://127.0.0.1:8777
```

打开 <http://127.0.0.1:8777>。

Windows 上推荐双击 `start.cmd`（自动找 JDK 8+、缺 jar 自动构建、启动后打开面板）；
Linux / macOS 运行 `./start.sh`（同样自动找 JDK、自动构建，默认只打印地址，`PULSE_OPEN=1` 自动打开）。
另有 `build.cmd`、`start-web.cmd`、`start-collector.cmd` 三个细分脚本。

**单机 Linux 一键启动（双层后台托管）**：

```bash
./start-linux.sh                     # 自动找 JDK 8 + 自动构建 + 后台拉起 Web 与 Collector
./start-linux.sh status              # 运行状态与健康检查
./start-linux.sh stop | restart
./start-linux.sh start --port 8799 --token mypass
./start-linux.sh start --embedded    # 只跑单进程
```

无需 root、无需 systemd；PID 写在 `.run/*.pid`，日志在 `.run/logs/`。详见「部署」。

**多机部署：被监控机只跑采集器**（Web 在另一台机器）：

```bash
./start-collector.sh --push-to http://10.0.0.5:8777 --token mypass --host-name web-01
./start-collector.sh status | stop | restart
./start-collector.sh once            # 采一次打印 JSON，排查用
```

## 命令行参数

**pulse-web**

| 参数 | 默认 | 说明 |
| --- | --- | --- |
| `--host` | `0.0.0.0` | 监听地址；只允许本机访问时设 `127.0.0.1`（默认无口令，见安全提示） |
| `--port` | `8777` | 端口 |
| `--embedded` | 关 | 内嵌采集器（单进程模式） |
| `--config` | `config.json` | 配置文件路径（也可用 `PULSE_CONFIG`） |
| `--token` | 空 | 启用后 `/api/*` 需要 `x-token` 头或 `?token=`（也可用 `PULSE_TOKEN`） |
| `--host-name` | 自动 | 仅内嵌模式：上报的主机名（单机时也会进 `(host, key)`） |
| `--open` | 关 | 启动后打开浏览器 |

**pulse-collector**

| 参数 | 默认 | 说明 |
| --- | --- | --- |
| `--push-to` | 空 | Web 地址，如 `http://127.0.0.1:8777`；不填则只在本机暴露诊断端点 |
| `--agent-port` | `8778` | 本机诊断端口，`0` 关闭 |
| `--agent-host` | `0.0.0.0` | 诊断端点绑定地址；跨机时 Web 要回连 `/detail`，默认全开。**该端口无鉴权**，只用本机时改 `127.0.0.1` 或用防火墙限制来源 |
| `--host-name` | 自动 | 上报的主机名，默认 `COMPUTERNAME` → `$HOSTNAME` → `/etc/hostname` → 反查；容器里建议显式指定 |
| `--interval` | `2` | 初始采样间隔（0.5–10 秒），推模式下会被 Web 配置覆盖 |
| `--token` | 空 | 与 Web 一致时自动带 `x-token` |
| `--once` | — | 只采一次并打印 JSON，排查用 |

## HTTP 接口

`/api/*` 在启用口令后需要 `x-token: <token>` 头或 `?token=<token>`。

| 方法 | 路径 | 说明 |
| --- | --- | --- |
| GET | `/api/health` | 存活、数据源、SSE 连接数、已接入主机（`hosts` 名字数组 + `host_list` 明细） |
| GET | `/api/hosts` | `{hosts: [...], active: "..."}`；每台含 OS、核数、服务数、告警数、`online`、`age`、`grace`、`last_seen` |
| GET | `/api/snapshot?host=` | 完整快照；`host` 省略时用最近推送的那台，无数据返回 503 |
| GET | `/api/stream` | SSE，`retry: 2000`，15 秒心跳；每帧带 `host` 与 `hosts` |
| GET | `/api/history?host=&key=&limit=180` | 历史点；服务传 `key=`，整机传 `key=__system__`（`name=` 兼容旧前端），`limit` 上限 180 |
| GET | `/api/service?host=&key=` | `{service, processes}`，进程明细含每实例端口 / 路径 |
| GET / POST | `/api/config` | 读 / 深合并写配置，POST 返回落盘后的完整配置 |
| POST | `/api/watch` | 加入监控：`{"key":"...","cpu":40,"mem_mb":800}`（`key` / `name` / `match` 至少一个） |
| DELETE | `/api/watch/{key}` | 移出监控（按 `key` 或 `name` 匹配） |
| POST | `/api/mute` | `{"minutes":15}` / `{"minutes":0}` / `{"forever":true}`，全局生效 |
| POST | `/api/ingest` | 采集器推送入口（Web 内部使用），缺少 `services` 返回 400 |
| GET | `:8778/health`、`/snapshot`、`/detail?key=` | 采集器诊断端点（无鉴权） |

静态资源：`/` → `index.html`，`/favicon.ico` → `favicon.svg`，`/static/*`；
HTML 不缓存，其余资源 `max-age=60`。

## 数据是怎么来的

| 指标 | Windows 实现 | Linux 实现 |
| --- | --- | --- |
| 进程列表 | `NtQuerySystemInformation(SystemProcessInformation)`，一次调用拿 PID / 线程数 / 工作集 / User+Kernel 时间 / 创建时间 / 会话 | 扫 `/proc/[pid]/stat` |
| CPU% | 两次采样 `UserTime+KernelTime` 增量 ÷ 墙钟 ×100（相对单核，可到 100×N） | `utime+stime` jiffies 增量 |
| 系统 CPU | `GetSystemTimes` 增量；每核用 `SystemProcessorPerformanceInformation` | `/proc/stat` |
| 内存 / 交换 | `GlobalMemoryStatusEx`（交换 = pagefile − 物理内存） | `/proc/meminfo` |
| 磁盘 | `File.getTotalSpace/getUsableSpace` | 同上 |
| 网络累计 / 速率 | `GetIfTable2` 的 64 位 `InOctets/OutOctets` | `/proc/net/dev` |
| 监听端口 | `GetExtendedTcpTable(TCP_TABLE_OWNER_PID_LISTENER)` | `/proc/net/tcp{,6}` 取 LISTEN 的 inode，再用 `/proc/[pid]/fd` 的 `socket:[inode]` 反查进程 |
| backlog | 由监听表直接给出队列长度 | LISTEN 行的 `tx_queue:rx_queue` 后半段（等价 `ss -lnt` 的 Recv-Q） |
| exe / 启动命令 / 账户 | `OpenProcess` + `QueryFullProcessImageNameW`；token + `LookupAccountSidW` | `/proc/[pid]/exe` 软链、`cmdline`（读不到 exe 时用首个参数兜底）、`status` 的 Uid 反查 `/etc/passwd` |

- 端口扫描固定 **15 秒**一轮，与采样间隔解耦：它要遍历 `/proc/*/fd`，比采样本体贵得多。
  端口数据与进程帧在同一轮聚合里对齐，不会出现「端口是新的一帧、进程是旧的」。
- `system.port_coverage` 是「能读到端口的进程占比」。非 root 时明显小于 1，顶栏会亮「端口不全」徽标。
- 内存页大小从 `/proc/self` 反推，ARM 的 64K 页机器不会把 RSS 算成 1/16。

### 服务是怎么归组的

进程的 `comm`（`/proc/[pid]/stat` 括号里那 15 个字符）只说明「用什么程序跑的」：20 个业务都用
`java -jar` 起时 comm 全是 `java`，按它分组会把不相干的业务并成一行。所以采集器按下面的顺序取
「服务身份」，前一级命中就不再往下看：

| 优先级 | 来源 | key 形态 | 例子 |
| --- | --- | --- | --- |
| 1 | cgroup 里的 systemd unit（模板 `app@N` 归一到 `app@`） | `systemd:<unit>` | `systemd:pulse-web.service` |
| 2 | cgroup 里的容器 / K8s Pod | `container:<id>` / `k8s:<pod-uid>` | `container:3f9a1b2c4d5e` |
| 3 | 解释器 + 运行物（java 取 `-jar` 全路径，python 取脚本或 `-m`） | `runtime:java:<path>` | `runtime:java:/opt/pay/app.jar` |
| 4 | 可执行文件全路径 | `exe:<path>` | `exe:/opt/app/bin/app` |
| 5 | comm（旧行为） | `comm:<name>` | `comm:nginx` |

- 同一个 key 的多个进程合并成一行（`count=N`），CPU / 内存累加、端口取并集；不同 key 一定分开。
- 展示名（`name`）只给人看：unit 去掉 `.service`、jar 取文件名；**重名时补父目录**
  （`pay/app.jar` / `risk/app.jar`），所以 20 个都叫 `app.jar` 的业务也不会再次并成一行。
- 只有「含糊」的进程才读 cgroup / cmdline（comm 是通用运行时，或同名进程不止一个），
  结果按 `(pid, 启动时间)` 缓存，稳态下几乎不产生额外 IO。

监控名单、告警、历史曲线、详情接口一律按 `key` 寻址：

```json
"watch": [
  { "key": "runtime:java:/opt/pay/app.jar" },
  { "match": "/opt/pay/.*\\.jar" },
  { "name": "legacy-name" }
]
```

- `key` 精确匹配优先，其次 `match` 正则（作用于 key / 运行物 / 启动命令 / exe / 展示名），
  最后退回旧的 `name` 精确匹配。
- 未写 `key` 的老配置按 `name` 匹配，行为不变；命中且 key 与 name 不同时，Web 日志提示一次
  「建议改成 key」，不会自动改配置。
- 写错的正则不生效，但不影响其它规则（设置面板会在保存前拦住）。

### 合并之后，阈值按哪个数判定

一个服务合并了 20 个实例后，「CPU 200%」算不算超标取决于口径。接口同时给三个值：

| 字段 | 含义 | 用途 |
| --- | --- | --- |
| `cpu` / `mem_mb` | 所有实例合计 | 看服务总占用、内存占比 |
| `cpu_max` / `mem_max` | 单个实例的最大值 | **默认的阈值判定口径** |
| `cpu_avg` / `mem_avg` | 合计 ÷ 实例数 | 看基线，判断是不是个别实例异常 |

口径由 `thresholds.cpu_mode` / `thresholds.mem_mode` 控制，取值 `max`（默认）或 `sum`：

```json
"thresholds": { "service_cpu": 60, "service_mem_mb": 1024, "cpu_mode": "max", "mem_mode": "max" }
```

- 默认 `max`：20 个实例各 10% 不会凑成 200% 触发 60% 的告警；某个实例飙到 80% 才会报，
  文案写成「`pay/app.jar` CPU峰值：80%，超过阈值 60%（20 个实例，合计 900%）」。
- 切 `sum`：按服务总占用判定，适合「这个业务整体不该超过 N%」。
- 监控名单里可按服务覆盖：`{ "key": "...", "cpu_mode": "sum" }`。
- 历史每点存 5 列（合计 + 峰值），切口径不用清历史。
- 表格 CPU / 内存列显示的就是判定值，悬停可看峰值、合计、均值。

## 端口即实例身份

同一服务在一台机器跑多个实例（`--server.port=8881/8882/8883`）时，pid 会变，端口不会。
所以实例身份取监听端口：

```
instId = "port:" + 主端口          // 有监听端口
主端口 = 所有监听端口里最小的那个（仅第一帧）
无监听端口的进程 → 不生成实例     // sshd 会话、cron、纯 worker 没有稳定身份
```

**主端口是粘性的（sticky）**：第一帧取最小，之后只要这个端口还在监听就一直沿用它。

- 管理口开了关、关了开，不会把已经稳定的身份抢走（`8005 + 8080` → 首帧 8005，8005 掉线后切 8080，
  8005 再回来仍是 8080）；
- 只有粘住的端口**真的不再监听**才切换，并打一条
  `[pulse] 实例身份修正：pid 1234@5678 的 port:8005 已不再监听，改用 port:8080`；
- 进程退出后粘性记录被清理；pid 被复用时靠「pid + 启动时刻」区分，不继承上一个进程的身份；
- 因此 `instances[].id` 在一次进程生命周期内稳定，历史曲线和实例阈值不会因端口抖动而断。

早期版本的全局「不参与身份识别的端口」表（`ports_ignore`）**已移除**：

- 配置里不再有该字段，旧 `config.json` 的残留会在下次保存时被剔除；
- 采集器也不再排除自己的诊断端口——它就是一个普通服务，会以 `port:8778` 出现。
  嫌碍眼就用 `exclude`（按服务名排除）挡掉；
- 「主端口」完全由「最小端口 + 粘性」决定，没有隐藏规则。

几个必须知道的口径：

- **共享端口只算一个实例**：`SO_REUSEPORT` / nginx worker / gunicorn preload 会有 N 个 pid 监听同一端口。
  这时 `instances[]` 只有一条，`shared=true`，CPU / 内存是 **N 个进程的合计**。
- **一个进程多个端口**：取主端口（定下后粘住），其余端口仍在 `ports` / `port_stats` 里可见，
  但不会因此多出实例。
- **快照里 `instances` 上限 20 条**（按 CPU 降序），`inst_count` 仍是真实总数；
  超出的截断只影响展示与实例级判定。
- **`count` 是进程数，`inst_count` 是端口实例数**，两者不相等是正常的（无端口进程不计入实例）。

## 端口积压与端口消失

`PortScanner` 除了 `pid → 端口`，还保留 LISTEN 行的队列长度：它是「已完成三次握手、还没被 accept」
的连接数。进程 CPU 只有 5% 但连接全排在队列里时，只有这个数字能看出来。

| 告警 | key | 触发 | 防抖 |
| --- | --- | --- | --- |
| 端口积压 | `svc:<key>:backlog` | 该服务任一端口 backlog > `port_backlog`（默认 0 = 关闭） | `port_sustain_seconds` |
| 实例积压 | `svc:<key>@port:8881:backlog` | 该实例 backlog > 实例阈值（只有显式配了 `backlog` 才判） | `port_sustain_seconds` |
| 端口消失 | `svc:<key>:port:<port>:gone` | 上一帧在监听、这一帧消失 | `port_gap_seconds`（需 ≥ 2 个扫描周期） |
| 端口数偏离 | `svc:<key>:portcount` | 监听端口数 ≠ `expected_ports` | `instance_sustain_seconds` |

- 只对**监控名单里**（或开了 `alert_all_services`）的服务判定，和 CPU / 内存口径一致。
- 端口恢复会发一条 `ok` 事件。
- 配了「监控端口」时，以上三条只看白名单内的端口；留空则看全部。
- 端口消失后不再报「可能已重启」——端口变化已经说明了实例增减，再报重启只会误导。
- 「端口数偏离」在 pid 少一个但进程还在（线程池没退出、端口没释放）时比实例数更早发现。

## 监控名单：监控端口与单实例阈值

**设置 → 监控名单**，每行 = 一条规则（`key` / 名称 / 正则 + 服务级阈值 + 实例数 + 端口数），
下面挂一块「监控端口」：

```
监控端口  留空 = 该服务全部端口；点标签可设这个端口的独立阈值
[ 8881 × ]  [ 8882 • × ]
[ 8080（本规则下 N 个端口，可下拉选） ]      [+ 添加端口]
    ↓ 点标签展开
port:8881   [CPU%]  [内存MB]  [积压]  [收起]
```

**监控端口（`watch[].ports`）决定判定范围**：

- **留空 = 该服务的全部监听端口**（与没有这个功能时完全一致）；
- 填了之后，端口消失、服务级积压、端口数偏离都**只在这些端口上判**；
- 输入框可下拉选「这条规则命中的服务」当前的端口，也能手填 `8080` 或 `port:8080`；
  回车或点「+ 添加端口」入列，重复会被拦下；
- 标签按端口号升序，小圆点表示该端口设了独立阈值，点标签展开 / 收起阈值行；
- 规则归属按**第一条命中**算：被前面规则认领的服务不会再出现在后面规则的候选里，
  后面那条会提示「可能被前面的规则覆盖」——这不是 bug，同一个服务只用第一条规则的阈值；
- 只接受 `1..65535`，去重、最多 64 个；空数组不落盘。

**单实例阈值（`watch[].instances`）作用在 `port:<主端口>` 上**：

- 某格留空 = 该项仍按服务级判定；三项都留空则不写进 `instances`，但端口标签保留
  （「只监控这个端口、不设独立阈值」是合法状态）；
- 覆盖链：`instances[instId] > watch(cpu/mem_mb) > group > global`；
  `backlog` 没有 group 层，直接 instance > global；
- **逐项判定**：只有显式填了某一项的实例才按该项判（快照里对应 `cpu_own` / `mem_own` / `backlog_own`）。
  没填的那项阈值会回退到服务级 / 全局，但**不按实例再报一条**；反过来，只配积压的实例也不会冒出 CPU 告警；
- `instances` 的 key 必须是 `port:<主端口>`；只写数字（`"8080"`）会被自动补成 `port:8080`，
  否则永远匹配不到实例，而且是静默失效；
- 告警 key 形如 `svc:<key>@port:8881:cpu|:mem|:backlog`。命中时服务行标红、实例子表对应行左侧一条竖线、
  对应单元格变琥珀色——避免「表格一片绿、告警列表却在响」；
- 只想盯某个实例、不要服务级噪音：把该规则的 CPU / 内存填 `0`（0 = 不判），只留这个端口的阈值。

等价 JSON：

```json
"watch": [
  {
    "key": "systemd:pay.service",
    "ports": [8881, 8882],
    "expected_instances": 2,
    "expected_ports": 2,
    "instances": {
      "port:8881": { "cpu": 30 },
      "port:8882": { "cpu": 80, "backlog": 500 }
    }
  }
]
```

- 旧配置只有 `instances`、没有 `ports` 时，界面会把 `instances` 的端口自动补成标签，保存后一并写入 `ports`。
- `expected_ports` 与 `expected_instances` 是两件事：前者数监听端口（配了监控端口时只数白名单内的），
  后者数进程（`count`）；共享端口时两者不等。两个都用 `instance_sustain_seconds` 防抖，滚动发布不误报。

### 实例数告警：比阈值更早发现「少了两个」

```json
"watch": [ { "key": "runtime:java:/opt/pay/app.jar", "expected_instances": 20 } ]
```

- 实际数量与期望不一致就告警，标题「`pay/app.jar` 实例不足 / 实例数超出」，正文写缺（多）几个；
- 少于一半或一个不剩判 `critical`，多了判 `warn`（多起来通常是发布没退旧实例）；
- 回到期望值立刻发恢复事件，并从活动告警里移除；
- 防抖用 `instance_sustain_seconds`（默认 15 秒）：滚动发布时实例数必然短暂变少，
  用 CPU 那套 4 秒防抖会每天产出误报；
- 表格「实例」列显示成 `18/20`（少于期望标红，多于期望标黄）。简写 `expect` 也认。

## 多主机：告警 key 与历史都带 host 前缀

一个 Web 可以接多台采集器。两台机器跑同一个 jar 是常态（`/opt/pay/app.jar` 在 6 台机器上各一份），
所以主机必须进标识：

| 维度 | 单机 | 多机 |
| --- | --- | --- |
| 快照 | `snapshot.services[]` | `snapshot.host.name` 区分，`/api/snapshot?host=` 取指定机器 |
| 告警 key | `svc:runtime:java:/opt/pay/app.jar:cpu` | `web-01\|svc:...:cpu` |
| 历史键 | `runtime:java:/opt/pay/app.jar` | `web-01\|runtime:java:/opt/pay/app.jar`（整机 `web-01\|__system__`） |
| 重启检测 | 一份 PID 基线 | 每台一份，A/B 交替推送不会误判 |
| 静音 | 一个开关 | 仍全局：一次静音所有主机，解除时按主机分别补报 |

- 告警对象与事件额外带 `host` 字段；浏览器通知的 `tag` 用完整 key，多机同类告警不会互相顶掉。
- 顶栏主机下拉（只有一台时自动隐藏），选项标「离线 / 多久没数据 / N 告警」；切换后表格、KPI、
  走势、告警记录、CSV 导出全部跟着切，选择记在 `localStorage`。
- 存活判定看「Web 收到数据的时刻」，不看采集机自报的 `ts`：内网机器常常没做时间同步，
  用 `ts` 相减会把正在推数据的机器标成离线。
- 离线窗口随该机采样间隔自适应：`4 × interval`，下限 15 秒、上限 120 秒。
- 机器离线后，下拉里的告警数标「N 告警·离线前」——那是它最后一次上报的活动告警，
  不是实时值，但也不会凭空消失（`alerts_stale` 同口径）。
- 24 小时没有推送的主机从内存剔除（`hosts`、告警引擎、历史一起清），避免换过 `--host-name`
  的旧条目永久挂在「离线」。

## 告警记录：从流水账按故障浏览

「服务列表」旁的「告警记录」页签用于回看 `snapshot.events`，不是简单的时间倒序平铺：

- **按级别筛选**：全部 / 严重 / 警告 / 提示，按钮上的数字始终按全量统计；恢复事件归在「提示」筛选里，
  行内仍用绿色「恢复」标签显示。
- **关键词搜索**：同时匹配标题、正文和告警 key，例如服务名、端口或 `svc:`；空结果可一键清除筛选。
- **合并重复**：默认开启，同一 key 的持续告警在 **10 分钟**内合并成一行，显示 `×N`；
  展开可看首次 → 最近一次的时间和单条数值。期间升级过严重级别时按最高级别显示；
  恢复事件单独成行，不会把原来的严重告警盖成绿色。关闭「合并重复」可查看全部原始记录。
- **展开明细**：显示时间范围、级别、数值 / 阈值（阈值大于 0 时）、主机与完整 key。
  服务仍存在时，可从「在服务列表中查看」直接跳回对应行并回填搜索。
- **CSV 导出**：导出当前级别 + 搜索条件下的**原始事件**（不受合并影响），包含时间、级别、主机、
  标题、正文、key、数值、阈值和静音期，文件名形如 `pulse-alerts-YYYYMMDD-HHmm.csv`。
- **新事件提醒**：停留在服务列表时，新告警会让「告警记录」徽标变红；切回该页后清除。
- **按主机隔离**：切换主机时重置筛选之外的展开状态与事件游标，避免把另一台机器的记录混在一起。
- **容量可配置**：每台主机默认保留最近 200 条，可在「阈值与推送 → 生效范围与通知 → 告警记录保留条数」
  或 `config.json` 的 `event_limit` 调整（40–1000）；调小立即淘汰旧记录，工具条会显示当前上限。
- **阅读位置**：用户已向下滚动时，新事件插入顶部会保持底部距离，避免正在看的历史突然跳动。

筛选偏好保存在浏览器 `localStorage`（`pulse.evLvl` / `pulse.evMerge`），刷新后保留。
告警记录仍是采集器内存中的最近事件窗口，并不会因为导出或合并而删除数据。

## 视图分组：业务线 / 端口分组 / 端口高亮

分组只影响**显示顺序与折叠**，不影响告警判定、历史曲线、CSV 导出（它们仍按服务 key）。

**业务线（`groups`）**：按正则归组，按配置顺序先命中的优先。

```json
"groups": [
  { "name": "支付线", "match": "/opt/pay/.*" },
  { "name": "风控线", "match": "/opt/risk/.*" }
]
```

**端口分组（`port_groups`）**：不想写正则、只想「监听这几个端口的服务算一类」时用。

```json
"port_groups": [
  { "name": "中间件", "ports": [6379, 11211] },
  { "name": "网关", "ports": [80, 443] }
]
```

- 判据是**服务级端口并集**（`services[].ports`）与该组 `ports` 有交集；共享端口、多实例都算，
  没有监听端口的服务（纯 worker、cron）不会被命中。
- **优先级高于业务线正则**：先按端口分组匹配，没命中才走 `groups` 的正则。
  端口是显式点名的，比模糊正则更确定。
- 面板里的输入框支持下拉（候选＝当前快照所有服务的端口）和手填，`8080` 与 `port:8080` 都认；
  同一个端口配在两条分组里时，后面那条的标签标红并提示被谁占用——它不会生效。
- 端口做 `1..65535` 过滤 + 去重 + 最多 64 个；没加端口的分组不落盘（匹配不到任何服务）。

**面板里两张卡片各自独立**，两组数据不交叉；组名允许和业务线同名，同名在折叠视图里合并成一组。

**端口标签高亮**（服务行与实例子表同一套样式）：

用两个互不干扰的视觉通道：**填充色**表示是否属于「监控端口」，**描边色**表示是否属于「端口分组」。

| 样式 | 含义 | 来源 |
| --- | --- | --- |
| 淡紫底 + 靛蓝字 | 已纳入「监控端口」 | `services[].watch_ports` |
| 淡青底 + 墨绿字 | 属于某个「端口分组」 | `port_groups`（按配置顺序第一条生效） |
| 淡紫底 + 青色 1px 描边 | 两者都命中 | 同上 |

- 都用淡底色而不是实心亮块：表格里一屏可能几十个端口，实心块会把视线全吸走。
  颜色定义在 `--pv-watch-*` / `--pv-group-*` 两组变量里，浅色 / 深色主题各一套。
- 悬停提示具体来源（`已纳入监控端口` / `端口分组：中间件`），backlog 提示合并进同一个 tooltip。
- 用 `inset box-shadow` 而不是 `border` 画框，高亮前后标签尺寸不变，整行不会抖。
- 被高亮的端口**优先排进前三个**，否则端口多时会被 `+N` 折叠掉。

列表右上角勾上「按业务线」后，每组一行组头（`N 个服务 · M 个实例 · CPU 合计 · 内存合计`），
点组头收起 / 展开；没命中任何分组的服务归到「未分组」并排在最后。
只配了 `port_groups` 时这个开关同样可用。

## 行内展开实例

多实例服务的服务名前有 ▸，点开在行下方展开实例子表（端口 / CPU / 内存 / 线程 / PID / Backlog /
启动时间 / 启动命令，按 CPU 倒序）。实例数据优先取自快照 `instances[]`，不再每次回连采集器的
`/detail` —— 只有无端口服务才回落到 `/api/service`。表头区分「N 个端口实例」与「共 M 个进程」，
单实例且无端口时不显示这个入口（点「详情」看得更全）。

端口后面的小数字是 backlog，只在有积压时出现；超过该实例的 `thresholds.backlog` 会标黄。

## 配置项一览

`config.json` 首次启动自动生成，也可只改有需要的项（深合并，缺的用默认值）。完整默认值：

```json
{
  "interval": 2.0,
  "cooldown": 60,
  "event_limit": 200,
  "exclude": ["Idle", "System Idle Process", "Memory Compression", "Registry"],
  "notify_browser": true,
  "hide_system": true,
  "mute_until": 0,
  "thresholds": {
    "system_cpu": 85,
    "system_mem": 85,
    "disk": 90,
    "service_cpu": 60,
    "service_mem_mb": 1024,
    "cpu_mode": "max",
    "mem_mode": "max",
    "alert_all_services": false,
    "sustain_seconds": 4,
    "instance_sustain_seconds": 15,
    "port_backlog": 0,
    "port_sustain_seconds": 15,
    "port_gap_seconds": 30
  },
  "watch": [],
  "groups": [],
  "port_groups": []
}
```

| 键 | 默认 | 说明 |
| --- | --- | --- |
| `interval` | `2.0` | 采样间隔，钳制在 0.5–10 秒；推模式下由 Web 下发，采集器每 15 秒同步一次 |
| `cooldown` | `60` | 同一告警最短重复推送间隔，最小 5 秒 |
| `event_limit` | `200` | 每台主机内存中保留并展示的最近告警事件数，范围 40–1000；调小立即淘汰旧记录，重启后清空 |
| `exclude` | 4 个系统进程名 | 完全跳过的进程名，精确匹配 comm（不是服务 key，也不做正则） |
| `notify_browser` | `true` | 面板「浏览器系统通知」的默认值 |
| `hide_system` | `true` | 面板「系统进程」复选框的默认状态，只影响显示 |
| `mute_until` | `0` | 静音截止时间戳；永久静音用 2100-01-01 哨兵（JSON 里不能出现 Infinity） |
| `thresholds.system_cpu` | `85` | 整机 CPU 告警线（%） |
| `thresholds.system_mem` | `85` | 整机内存告警线（%） |
| `thresholds.disk` | `90` | 磁盘使用率告警线（%） |
| `thresholds.service_cpu` | `60` | 服务默认 CPU 线（相对单核 %） |
| `thresholds.service_mem_mb` | `1024` | 服务默认内存线（MB） |
| `thresholds.cpu_mode` / `mem_mode` | `max` | `max` 单实例峰值 / `sum` 全实例合计 |
| `thresholds.alert_all_services` | `false` | 开启后所有**非系统**服务都按默认阈值告警 |
| `thresholds.sustain_seconds` | `4` | CPU / 内存 / 整机持续超标多久才报（0–600） |
| `thresholds.instance_sustain_seconds` | `15` | 实例数 / 端口数偏离的防抖（0–3600） |
| `thresholds.port_backlog` | `0` | 端口积压阈值，0 = 关闭 |
| `thresholds.port_sustain_seconds` | `15` | 积压持续多久才报 |
| `thresholds.port_gap_seconds` | `30` | 端口消失确认窗口，需 ≥ 2 个端口扫描周期（30 秒） |
| `watch[]` | `[]` | 监控名单，见上一节；`cpu` / `mem_mb` 填 `0` 表示不判该项 |
| `groups[]` | `[]` | 业务线：`{name, match}` |
| `port_groups[]` | `[]` | 端口分组：`{name, ports[]}` |

**归一化规则**（`Config.sanitize`，写入即生效）：

- 未知的**顶层**键会被保留（深合并），但 `watch` / `groups` / `port_groups` 三个数组会被**重建**，
  未声明的字段不会保留；`ports_ignore` 已被显式删除。
- `watch[]` 条目必须有 `key` / `name` / `match` 之一，否则丢弃；`cpu` / `mem_mb` 接受数字或数字字符串。
- `instances` 只保留 `cpu` / `mem_mb` / `backlog`，空对象丢弃；裸端口 key 自动补成 `port:<n>`。
- `groups[]` 必须有 `name`；`match` 为空也保留条目（前端会提示），但不会命中任何服务。
- `port_groups[]` 必须有 `name` 且至少一个端口；重名的后一条直接丢弃。

## 快照字段一览

`/api/snapshot` 与 `:8778/snapshot` 结构一致，后者不含 Web 层补的字段。

```
{
  "ts": 1764825000.0, "time": "14:30:00", "interval": 2.0, "cost_ms": 12.4,
  "source": "NtQuerySystemInformation" | "procfs",
  "error": "",
  "host": { "name", "os", "cores", "uptime", "boot_time", "platform", "runtime", "agent_port" },
  "system": {
    "cpu", "per_core": [...],
    "mem":  { "total", "used", "percent" },
    "swap": { "total", "used", "percent" },
    "disk": { "mount", "total", "used", "free", "percent" },
    "net":  { "recv_rate", "sent_rate", "recv_total", "sent_total" },
    "load": [], "proc_count", "thread_count", "port_coverage"
  },
  "services": [ ... ],
  "alerts": [...], "events": [...],        // Web 层补；events 最多 event_limit 条
  "event_limit": 200,                       // Web 层补；每台主机当前保留容量
  "thresholds": {...}, "watch": [...],     // Web 层补
  "groups": [...], "port_groups": [...],
  "mute_until", "mute_forever", "hosts": [...]  // Web 层补
}
```

单个 `services[]` 元素：

| 字段 | 来源 | 说明 |
| --- | --- | --- |
| `key` / `name` / `label` | 采集器 | 服务身份与展示名（`name` 重名时补父目录） |
| `kind` / `unit` / `artifact` | 采集器 | 身份级别（systemd / container / runtime / exe / comm）与运行物 |
| `count` | 采集器 | 进程数 |
| `cpu` / `cpu_max` / `cpu_avg` | 采集器 | 合计 / 单实例峰值 / 均值（%） |
| `mem_mb` / `mem_max` / `mem_avg` | 采集器 | 同上（MB） |
| `mem_percent` / `mem_percent_max` | 采集器 | 占整机内存的百分比 |
| `threads` / `pids` | 采集器 | 线程合计 / 进程号列表 |
| `ports` | 采集器 | 该服务所有监听端口（升序并集，含管理口） |
| `port_stats[]` | 采集器 | `{port, backlog, pids[], shared}` |
| `instances[]` | 采集器 + Web | `{id, port, pids[], ports[], cpu, mem_mb, threads, backlog, shared}` 加 Web 补的 `watched`、`own`、`cpu_own`、`mem_own`、`backlog_own`、`thresholds{cpu,mem_mb,backlog}` |
| `inst_count` | 采集器 | 端口实例真实总数（`instances` 最多 20 条） |
| `cpu_max_id` / `mem_max_id` | 采集器 | 峰值所在实例 id |
| `username` / `exe` / `cmd` / `oldest_start` | 采集器 | 账户、路径、启动命令、最早启动时间 |
| `system` | 采集器 | 是否系统进程 |
| `watched` | Web | 是否命中监控名单 |
| `thresholds{cpu,mem_mb}` | Web | 该服务生效的服务级阈值 |
| `cpu_mode` / `mem_mode` | Web | 生效口径 |
| `expected_instances` / `expected_ports` | Web | 期望值，0 = 不检查 |
| `watch_ports` | Web | 监控端口白名单（空 = 全部） |
| `group` | Web | 归组结果（端口分组优先，其次业务线；空 = 未分组） |

## 性能（Windows 本机 32 核 / 380 进程实测）

| 项 | 数值 |
| --- | --- |
| 单轮采集耗时 | **10–22 ms**（页面顶部「采集耗时」实时显示） |
| 采集器 CPU | ~1%（单核百分比） |
| Web 进程 CPU | ~0% |
| 内存 | 采集器 ~120 MB、Web ~110 MB（JVM 基线） |
| `/api/snapshot` | 10–16 ms（32 KB） |
| 前端渲染 | 表格增量更新，100+ 行约 1–2 ms |

Linux 上单轮采集量级相近；端口扫描单独跑（15 秒一轮），不占采样主循环。
Java 版把「补全 exe / 账户」和「端口扫描」彻底移出主循环——采样线程只做一次系统调用，其余靠缓存。

## 与 psutil 数值对齐验证

同一时刻对比两条实现（Windows 本机）：

```
mem.total      Java 68334641152   psutil 68334641152   0.0%
mem.used       Java 24843390976   psutil 24802279424   0.2%
disk.total     Java 1023891820544 psutil 1023891820544 0.0%
net.recv_total Java 33192543040   psutil 33192546615   0.0%
net.sent_total Java 2925130370    psutil 2925132623    0.0%
```

踩过的坑（都已修，写在这里省的以后重犯）：

1. **`Memory.getInt()` 收的是相对偏移**，不是绝对地址——传 `nativeValue+offset` 会直接越界。
2. **`GetTokenInformation` / `LookupAccountSidW` 在 `advapi32`**，放 `kernel32` 会 `UnsatisfiedLinkError`；
   而且被 `catch(Throwable)` 吞掉后表现为「exe 也全空」。
3. **`GetIfTable2` 会把 WFP/QoS 过滤层当成同名网卡返回**，计数器与真实网卡完全相同，不去重流量会翻 4 倍。
   判据是 `InterfaceAndOperStatusFlags & 0x02`（FilterInterface）。
4. **`MIB_TCPROW_OWNER_PID` 的端口是网络字节序**，要 `((p & 0xFF) << 8) | ((p >> 8) & 0xFF)`。
5. **JSON 里别写 `Infinity`**（永久静音用 2100-01-01 哨兵），前端 `JSON.parse` 会直接抛错。
6. **Linux 端口只能靠 inode 关联**：`/proc/net/tcp` 给的是 socket inode，要遍历 `/proc/[pid]/fd` 的
   `socket:[inode]` 才能落到进程；这条路径对跨账户进程需要 root，非 root 时端口列会是空的（`ss -p` 同理）。
7. **`rx_queue` 只在 LISTEN 行等于 backlog**：已建立连接的行里它是接收缓冲区积压，不能当 backlog 用。

## 目录结构

```
pulse-monitor-java/
├── pom.xml                     父 POM（JDK 1.8 编译目标，模块聚合）
├── config.json                 运行配置（首次启动自动生成）
├── pulse-core/                 共享层：JSON、配置、告警引擎、HTTP 工具
│   └── io/pulse/core/          Json / Config / AlertEngine / M / Http
├── pulse-collector/            采集层
│   └── io/pulse/collector/     Win32 / WinProcessSource / LinuxProcessSource
│                               WinProbe / LinuxProbe / SystemProbe / PortScanner
│                               Enricher / ProcIdentity / ServiceAggregator / ProcRow
│                               Engine / AgentServer / CollectorMain
├── pulse-web/                  Web 层
│   ├── io/pulse/web/           WebMain / Hub / SseHub
│   └── resources/static/       index.html / style.css / app.js / favicon.svg
├── deploy/                     systemd 单元（collector + web）
├── Dockerfile                  仅 Web 层进容器
├── build.cmd / start*.cmd      Windows 双击脚本
├── start.sh                    Linux/macOS 一键（前台单进程）
├── start-web.sh                Linux 单进程启动（精简版）
├── start-linux.sh              Linux 单机一键（双层后台 + status/stop/restart）
├── start-collector.sh          Linux 只跑采集器（推远端 Web）
├── .workbuddy/e2e/             离线回归脚本（端口身份 / 聚合 / 告警判定）
└── .run/                       start-linux.sh 运行时生成：PID + 日志（已 gitignore）
```

## 部署

**Linux / 服务器**

*方式一：单机一键脚本（推荐单机快速上手，无需 root）*

```bash
./start-linux.sh                 # 自动找 JDK 8 + 缺 jar 自动构建 + 后台拉起两层
./start-linux.sh status          # 状态 / 健康检查
./start-linux.sh stop
```

默认 Web 监听 `0.0.0.0:8777`、Collector 推 `127.0.0.1:8777`，可用
`PULSE_HOST/PULSE_PORT/PULSE_TOKEN` 或命令行参数覆盖（见 `./start-linux.sh --help`）。

**跨账户的端口 / 路径需要额外权限**：非 root 账户读不到其他账户进程的 `/proc/[pid]/fd` 与 `exe` 软链
—— 要么用 root 运行，要么给采集器 `CAP_SYS_PTRACE`（`deploy/pulse-collector.service` 已带
`AmbientCapabilities`）。进程以 nohup 后台驻留，PID / 日志在 `.run/`；开机自启仍用 systemd。

*方式一之二：只跑采集器（Web 在另一台机器上）*

```bash
./start-collector.sh --push-to http://10.0.0.5:8777 --token mypass --host-name web-01
./start-collector.sh status      # PID + 诊断端点探活 + Web 连通性 + 最近日志
./start-collector.sh stop | restart
./start-collector.sh once        # 前台采一次打印 JSON，不推送
```

- 只有 jar 的机器也能用：把 `pulse-collector.jar` 和 `start-collector.sh` 放同一目录即可
  （按 `./pulse-collector.jar` → `pulse-collector/target/*.jar` 找；找不到且当前目录是源码仓库时自动构建）。
- PID 文件与 `start-linux.sh` 共用 `.run/collector.pid`，不会起两份（否则 8778 撞端口，
  面板里两个同名主机还会互相覆盖）。
- 启动顺序无所谓：Web 没起来时采集器照常采样并持续重试，Web 起来后自动接上（`status` 会提示「Web 暂不可达」）。
- `--token` 必须和 Web 一致，否则 `/api/ingest` 返回 401，面板里这台机器永远没数据（脚本启动末尾会提醒）。

*Windows：只跑采集器（`start-collector.cmd`）*

```bat
start-collector.cmd --push-to http://10.0.0.5:8777 --token mypass --host-name web-01
start-collector.cmd once        :: 采一次打印 JSON，不推送
start-collector.cmd --help
```

- 参数与 `start-collector.sh` 对齐，也认 `PULSE_PUSH_TO` 等环境变量；`--key value` 与 `--key=value` 都行，
  只给一个 URL 等价于 `--push-to`。
- 前台运行，`Ctrl+C` 停止（cmd 会追问 `Terminate batch job`，按 `Y`）；长期驻留用「任务计划程序」或 `nssm`。
- 启动前检查 8778 是否被占用；退出时打印返回码——`401` 就是 token 与 Web 不一致。
- `.cmd` 必须保持 **CRLF 换行 + GBK 编码**：cmd.exe 读 LF 结尾的批处理会丢字符，UTF-8 中文在中文控制台是乱码。

*方式二：systemd 服务（推荐服务器长期运行，需 root）*

```bash
mvn -DskipTests package
sudo mkdir -p /opt/pulse && sudo cp pulse-*/target/*.jar /opt/pulse/
sudo cp config.json /opt/pulse/
sudo cp deploy/pulse-*.service /etc/systemd/system/
sudo systemctl enable --now pulse-web pulse-collector
```

Web 用 `--host 0.0.0.0`，前面挂 Nginx 时记得关代理缓冲，否则 SSE 会被攒住：

```nginx
location / {
    proxy_pass http://127.0.0.1:8777;
    proxy_buffering off;
    proxy_read_timeout 3600s;
}
```

**Docker**：只跑 Web 层，采集器留在宿主机（容器看不到宿主机进程）。

```bash
docker build -t pulse-web:2.0 .
docker run -d -p 8777:8777 -v $(pwd)/data:/data pulse-web:2.0
java -jar pulse-collector.jar --push-to http://127.0.0.1:8777
```

**多主机**：每台机器跑一个采集器，指向同一个 Web：

```bash
java -jar pulse-collector.jar --push-to http://monitor.local:8777 --agent-host 0.0.0.0
```

Web 顶栏会出现主机下拉，`/api/health` 的 `host_list` 也能看到全部已接入主机。
告警与历史按主机隔离，静音仍是全局。

## 告警语义

| key | 级别 | 触发 | 恢复 |
| --- | --- | --- | --- |
| `system_cpu` | warn | 整机 CPU > `system_cpu` 且持续 `sustain_seconds` | 降回阈值以下 |
| `system_mem` | warn | 整机内存 > `system_mem` | 同上 |
| `disk` | warn | 磁盘使用率 > `disk` | 同上 |
| `svc:<key>:cpu` | warn | 服务 CPU（按 `cpu_mode`）> 服务阈值 | 同上 |
| `svc:<key>:mem` | warn | 服务内存（按 `mem_mode`）> 服务阈值 | 同上 |
| `svc:<key>:count` | warn / critical | 实例数 ≠ `expected_instances` | 回到期望值 |
| `svc:<key>:portcount` | warn / critical | 监听端口数 ≠ `expected_ports` | 同上 |
| `svc:<key>:backlog` | warn | 任一端口的积压 > `port_backlog` | 队列回落 |
| `svc:<key>@<instId>:cpu` / `:mem` / `:backlog` | warn | 实例值 > 实例阈值（逐项门控） | 回落 |
| `svc:<key>:port:<port>:gone` | warn | 端口上一帧在监听、这一帧消失且持续 `port_gap_seconds` | 端口恢复监听 |
| `life:<key>` | info / warn | 进程换新（可能已重启）/ 服务所有实例消失 | 自然过期 |
| `mute:summary` | info | 静音结束时汇总期间被抑制的告警 | — |

补充语义：

- 单个服务 CPU 是**相对单核**百分比（100% = 占满 1 核，多线程可到 200%+），
  这样 60% 的阈值在 8 核和 64 核机器上含义一致；顶部卡片仍是整机占比。
- `cooldown`：同一告警最短重复推送间隔。
- 静音（定时 / 永久）：期间只采集不推送，被抑制的项记账；解除时补一条汇总并让仍超标的项立刻重推。
- 监控名单里的服务实例消失或换新时推「已退出 / 可能已重启」。
- 多主机时告警 key 带 `<host>|` 前缀，两台机器跑同一个 jar 的告警各自计数、冷却、恢复；静音仍是全局的。

## Linux 部署前检查清单

| 项 | 为什么 | 怎么做 |
| --- | --- | --- |
| 脚本是 LF | Windows 检出时被 `core.autocrlf` 转成 CRLF，`./start-linux.sh` 直接报 `bad interpreter: ...^M`；unit 文件也会解析异常 | 仓库已加 `.gitattributes`（`*.sh` / `*.service` 强制 LF）。别用 zip/scp 拷工作区，用 `git clone` 或 `git archive`；已拷过去的执行 `sed -i 's/\r$//' start-linux.sh deploy/*.service *.sh` |
| 配置目录可写 | `POST /api/config` 要写 `config.json`；`User=pulse` 而 `/opt/pulse` 属 root 时会静默失败（只在 stderr 留一行） | `chown -R pulse:pulse /opt/pulse`，或把 `--config` 指到 `/var/lib/pulse/config.json` |
| 主机名唯一 | 多机时 `(host, key)` 是主键，两台都叫 `localhost` / `unknown-host` 会互相覆盖 | 启动加 `--host-name web-01`，或 unit 的 `ExecStart` 加同名参数 |
| 口令 | 默认 `--host 0.0.0.0` 且 `PULSE_TOKEN` 为空，面板和 `/api/config`（能改阈值、加静音）对全网开放 | 设 `PULSE_TOKEN`，或 `--host 127.0.0.1` + Nginx 反代；采集器 `8778` 同理，只放行内网 |
| 权限 | 端口 / exe 路径靠 `/proc/<pid>/fd` 与 `exe` 软链 | root 运行，或 systemd 里 `AmbientCapabilities=CAP_SYS_PTRACE`（`deploy/pulse-collector.service` 已带） |
| 页大小 | ARM 服务器（RHEL / 麒麟 / aarch64）常见 64K 页，按 4K 算 RSS 会让内存少 16 倍 | 已改为直接问 JVM（`Unsafe.pageSize()`），拿不到才从 `/proc/self` 反推；启动日志打印 `page_size=...`，与 `ps` 量级不一致时会打「自检异常」 |
| 端口扫描权限 | 非 root 读不到其他账户进程的 fd，实例身份会不完整 | 看顶栏「端口不全」徽标或 `system.port_coverage`；按上面的权限项处理 |

## 故障排查

| 现象 | 原因 / 处理 |
| --- | --- |
| 面板一直「等待采集数据」 | Web 没收到推送：确认采集器 `--push-to` 指向 Web 地址与端口，`curl :8777/api/health` 看 `has_data` |
| 顶栏没有主机下拉 | 只有一台采集器在推送时自动隐藏；两台以上才出现 |
| 切换主机后某个主机 503 | 该机器还没推过第一帧：`/api/hosts` 看它的 `ts` / `online`，或检查这台的采集器日志 |
| 下拉里某台机器标「离线」，但表格数据还在跳 | 旧版本用采集机自报的 `ts` 判存活，两机时钟差超过 15 秒会误判；升级后看 `last_seen`。仍异常就 `date +%s` 对比两台，顺手装个 chrony |
| 下拉里的告警数一直不变 | 那台机器已离线，数字是最后一次上报的值并标「离线前」；恢复推送后自动变实时 |
| 两台机器同名服务只看到一台的告警 | 前端只展示当前选中主机的告警；切过去看，或看 `/api/health` 的 `host_list[].alerts` |
| 服务详情里进程表为空 | 分离模式下 Web 要回连采集器的 `--agent-port`；跨机时采集器需 `--agent-host 0.0.0.0` 且防火墙放行 |
| 端口列全空 | Linux 下 `/proc/[pid]/fd` 需要权限：采集器用 root 运行（或与目标服务同账户），否则只能看到自己账户进程的端口；容器内只能看到本命名空间的端口 |
| 顶栏出现「端口不全」徽标 | `system.port_coverage < 0.9`：多数进程的 fd 读不到，端口身份会缺失。用 root 或 `CAP_SYS_PTRACE` |
| 实例数比进程数少很多，展开只有 1 条 | 正常：只有监听端口的进程才生成实例。渲染进程、cron、worker 没有稳定身份，只计入 `count` |
| 发布时频繁报「端口已停止监听」 | `port_gap_seconds` 太小；它必须大于滚动重启的间隙（默认 30 秒，建议 ≥ 2 个扫描周期） |
| 某个服务身份从 8080 变成 8005 | 首帧取最小端口，而管理口更小。关掉管理口重启采集器让粘性重选；日志里有「实例身份修正」 |
| 一个端口的 CPU 显示为 300% | 共享端口（nginx worker / SO_REUSEPORT）：一个实例由 N 个进程组成，数值是合计，展开表标「共享」 |
| 实例阈值配了没反应 | key 必须是 `port:<主端口>`（裸数字会自动补全）；该实例是否在 `instances[]` 前 20 条内；看快照里的 `own` / `cpu_own` 是否生效 |
| 业务线/端口分组「命中 0」 | 端口分组优先级高于业务线；被前面规则认领的服务不会重复计入；规则名/端口是否真的匹配到服务 |
| 端口分组保存后消失 | 没加端口的分组不落盘（匹配不到任何服务）；名称重复时后一条被丢弃 |
| exe / 账户列部分为空 | Windows 受保护进程需要管理员权限；Linux 跨账户读不到 `exe` 时用 `cmdline` 首参数兜底，仍为空说明非 root |
| 页面 SSE 断开 | 反向代理缓冲没关，见上面的 Nginx 配置 |
| 编译报「不支持 release/source 1.8」 | 用 JDK 8 或更高版本执行 Maven，项目编译目标为 Java 8 |
| `./start-linux.sh` 报 `bad interpreter ... ^M` | 脚本被 Windows 换行污染，见「Linux 部署前检查清单」 |
| 两台机器的服务在面板里只剩一台 | 主机名撞了（都叫 `unknown-host` / `localhost`）：`/api/hosts` 看 `host_list`，用 `--host-name` 区分 |
| 改了阈值重启后没保存 | `config.json` 目录对运行账户不可写，日志里有「配置写入失败」 |
| 内存数值比 `ps` 小一截 | 先看采集器启动日志的 `page_size=`：64K 页内核上应为 65536。旧版本反推页大小时要求两次读数严格整除，RSS 变动一页就会静默回退 4K，内存正好少 16 倍；现已改用 `Unsafe.pageSize()` 并带启动自检 |
| 内存数值比 `-Xmx` 小很多 | 正常：`mem_mb` 是 RSS（已驻留物理页），`-Xmx` 只是保留的虚拟地址空间，堆页要写入才提交，G1 空闲时还会归还 OS |
| 实例内存小于服务总内存 | 正常：实例只由「有监听端口」的进程组成，无端口的 worker / 子进程只计入服务汇总 |

## 开发与回归

改动采集 / 聚合 / 告警判定后，先跑离线用例（不需要 root、Linux 或启动服务）：

```bash
bash .workbuddy/e2e/port_identity_check.sh     # 期望末行 PASS=N FAIL=0
```

它覆盖：backlog 解析、端口统计分组、主端口与粘性、无端口不生成实例、共享端口合并、
配置归一化与往返、端口白名单、实例级逐项门控、端口消失判定。

单独验证一次采集：

```bash
bash start-collector.sh once | python -m json.tool | head -40
# 或
java -jar pulse-collector/target/pulse-collector.jar --once
```

本地起一个临时 Web 做端到端：

```bash
java -jar pulse-web/target/pulse-web.jar --port 8799 --token t0k --config /tmp/pulse-test.json
curl -s -H 'x-token: t0k' 'http://127.0.0.1:8799/api/health'
```

注意：

- `app.js` 已超过 2500 行，新增函数前先 `grep "function <name>"` —— 同名函数会被后定义的覆盖，
  而且不会报错（曾因此让表格渲染出设置面板的标签组件）。
- 改 CSS 后用无痕 / 新 profile 截图，旧 profile 会命中 `style.css` 的磁盘缓存。
- `.cmd` 文件保持 CRLF + GBK；`.sh` / `.service` 保持 LF（`.gitattributes` 已约束）。
