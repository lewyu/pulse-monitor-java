# Pulse · Java 版（采集器 + Web 两层）

本机服务状态监控：实时展示每个服务的 CPU / 内存 / 线程 / 监听端口，指标超阈值时在页面内推送告警。
**按职责拆成两个可独立部署的进程**：

### 主页面一览
![img.png](img.png)
### 设置页一览
![img_1.png](img_1.png)
## 快速开始

需要 **JDK 1.8+**（编译目标为 Java 8，推荐 JDK 8）、**Maven 3.9+**。

```bash
# 构建（生成两个可执行 fat jar）
mvn -DskipTests package

# 方式 A：单进程（最省事，和 Python 版一样双击即用）
java -jar pulse-web/target/pulse-web.jar --embedded --open
#   Windows 也可以直接双击 start-web.cmd

# 方式 B：两层分离（推荐用于服务器 / 多主机）
java -jar pulse-web/target/pulse-web.jar --port 8777
java -jar pulse-collector/target/pulse-collector.jar --push-to http://127.0.0.1:8777
```

打开 <http://127.0.0.1:8777>。

Windows 上推荐直接双击 `start.cmd`（自动找 JDK 8+、缺 jar 时自动构建、启动后打开面板）；Linux/macOS 运行 `./start.sh`（同样自动找 JDK 8+、自动构建，默认只打印面板地址，`PULSE_OPEN=1` 可自动打开）；另有 `build.cmd`、`start-web.cmd`、`start-collector.cmd` 三个细分脚本。

**单机 Linux 一键启动（双层后台托管）**：

```bash
./start-linux.sh                 # 自动找 JDK 8 + 自动构建 + 后台拉起 Web 与 Collector
./start-linux.sh status          # 查看运行状态与健康检查
./start-linux.sh stop            # 停止全部
./start-linux.sh restart         # 重启
./start-linux.sh start --port 8799 --token mypass   # 自定义端口和口令
./start-linux.sh start --embedded                   # 只想跑单进程时
```

无需 root、无需 systemd；PID 写在 `.run/*.pid`，日志写在 `.run/logs/`。详见「部署」章节。

## 命令行参数

**pulse-web**

| 参数 | 默认 | 说明 |
| --- | --- | --- |
| `--host` | `0.0.0.0` | 监听地址；只允许本机访问时设 `127.0.0.1`（默认无口令，见下方安全提示） |
| `--port` | `8777` | 端口 |
| `--embedded` | 关 | 内嵌采集器（单进程模式） |
| `--config` | `config.json` | 配置文件路径（也可用 `PULSE_CONFIG`） |
| `--token` | 空 | 启用后 `/api/*` 需要 `x-token` 头或 `?token=`（也可用 `PULSE_TOKEN`） |
| `--open` | 关 | 启动后打开浏览器 |

**pulse-collector**

| 参数 | 默认 | 说明 |
| --- | --- | --- |
| `--push-to` | 空 | Web 地址，如 `http://127.0.0.1:8777`；不填则只在本机暴露诊断端点 |
| `--agent-port` | `8778` | 本机诊断端口，`0` 关闭 |
| `--agent-host` | `0.0.0.0` | 诊断端点绑定地址；跨机时 Web 要回连 `/detail`，所以默认全开，**该端口无鉴权**，只用本机时改 `127.0.0.1` 或用防火墙限制来源 |
| `--host-name` | 自动 | 上报给面板的主机名，默认 `$HOSTNAME` → `/etc/hostname` → 反查；多机部署或容器里建议显式指定 |
| `--interval` | `2` | 初始采样间隔，推模式下会被 Web 配置覆盖 |
| `--token` | 空 | 与 Web 一致时自动带 `x-token` |
| `--once` | — | 只采一次并打印 JSON，排查用 |

## 接口

与 Python 版保持**完全一致的 JSON 契约**，所以前端 `index.html / app.js / style.css` 一行没改（只把页脚的 “Python x.y” 改成读 `host.runtime`）。

| 方法 | 路径 | 说明 |
| --- | --- | --- |
| GET | `/api/health` | 存活、采集源、SSE 连接数、已接入主机（`hosts` 名字数组 + `host_list` 明细） |
| GET | `/api/hosts` | 主机清单：名字、OS、核数、服务数、告警数、最近推送时间、`online` |
| GET | `/api/snapshot?host=` | 完整快照（服务、系统指标、告警、事件、阈值、静音）；`host` 省略时用最近推送的那台 |
| GET | `/api/stream` | SSE，默认 `retry: 2000`，15s 心跳；每帧带 `host` 与 `hosts` |
| GET | `/api/history?host=&name=__system__&limit=180` | 历史点；服务维度传 `key=`，整机传 `name=__system__` |
| GET | `/api/service?host=&key=` | 服务详情 + 每个实例的 CPU/内存/线程/端口/路径 |
| GET/POST | `/api/config` | 读 / 深合并写配置 |
| POST | `/api/watch` | 加入监控 `{"key":"runtime:java:/opt/pay/app.jar","cpu":40,"mem_mb":800}` |
| DELETE | `/api/watch/{key}` | 移出监控 |
| POST | `/api/mute` | `{"minutes":15}` / `{"minutes":0}` / `{"forever":true}`（全局，一次静音所有主机） |
| POST | `/api/ingest` | 采集器推送入口（Web 内部使用） |
| GET | `:8778/snapshot`、`/detail?key=`、`/health` | 采集器诊断端点 |

## 数据是怎么来的

| 指标 | Windows 实现 | Linux 实现 |
| --- | --- | --- |
| 进程列表 | `NtQuerySystemInformation(SystemProcessInformation)`，一次调用拿 PID/线程数/工作集/User+Kernel 时间/创建时间/会话 | 扫 `/proc/[pid]/stat` |
| CPU% | 两次采样 `UserTime+KernelTime` 增量 ÷ 墙钟时间 ×100（相对单核，可到 100×N） | `utime+stime` jiffies 增量 |
| 系统 CPU | `GetSystemTimes` 增量；每核用 `SystemProcessorPerformanceInformation` | `/proc/stat` |
| 内存 / 交换 | `GlobalMemoryStatusEx`（交换 = pagefile − 物理内存） | `/proc/meminfo` |
| 磁盘 | `File.getTotalSpace/getUsableSpace` | 同上 |
| 网络累计/速率 | `GetIfTable2` 的 64 位 `InOctets/OutOctets` | `/proc/net/dev` |
| 监听端口 | `GetExtendedTcpTable(TCP_TABLE_OWNER_PID_LISTENER)` | `/proc/net/tcp{,6}` 取 LISTEN 的 inode，再用 `/proc/[pid]/fd` 里的 `socket:[inode]` 反查进程 |
| exe / 启动命令 / 账户 | `OpenProcess` + `QueryFullProcessImageNameW`；token + `LookupAccountSidW` | `/proc/[pid]/exe` 软链、`cmdline`（读不到 exe 时用首个参数兜底）、`status` 的 Uid 反查 `/etc/passwd` |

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
- 只有「含糊」的进程才去读 cgroup / cmdline（comm 是通用运行时，或同名进程不止一个），
  结果按 `(pid, 启动时间)` 缓存，稳态下几乎不产生额外 IO。
- 监控名单、告警、历史曲线、详情接口一律按 `key` 寻址：

```json
"watch": [
  { "key": "runtime:java:/opt/pay/app.jar" },
  { "match": "/opt/pay/.*\.jar" },
  { "name": "legacy-name" }
]
```

未写 `key` 的老配置按 `name`（展示名）匹配，行为与之前一致；`match` 是作用在 key / 运行物 /
启动命令 / exe / 展示名上的正则，适合批量纳入新业务。设置面板底部可以直接输入正则加一条规则
（保存前先在浏览器里校验，写错正则不会入库）；旧 `name` 规则命中且服务 key 与 name 不同时，
Web 日志会提示一次「建议改成 key」，不会自动改配置。

### 合并之后，阈值按哪个数判定

一个服务合并了 20 个实例后，「CPU 200%」到底算不算超标，取决于口径。接口里同时给三个值：

| 字段 | 含义 | 用途 |
| --- | --- | --- |
| `cpu` / `mem_mb` | 所有实例合计 | 看服务总占用、内存占比 |
| `cpu_max` / `mem_max` | 单个实例的最大值 | **默认的阈值判定口径** |
| `cpu_avg` / `mem_avg` | 合计 ÷ 实例数 | 看基线，判断是不是个别实例异常 |

口径由 `thresholds.cpu_mode` / `thresholds.mem_mode` 控制，取值 `max`（默认）或 `sum`：

```json
"thresholds": { "service_cpu": 60, "service_mem_mb": 1024, "cpu_mode": "max", "mem_mode": "max" }
```

- 默认 `max`：20 个实例各 10% 不会凑成 200% 触发 60% 的告警；某个实例独自飙到 80% 才会报，
  告警文案写成「`pay/app.jar` CPU峰值：80%，超过阈值 60%（20 个实例，合计 900%）」。
- 切 `sum`：按服务总占用判定，适合「这个业务整体不该超过 N%」的场景。
- 监控名单里可以按服务覆盖：`{ "key": "...", "cpu_mode": "sum" }`。
- 内存默认同样是 `max`（单实例膨胀才告警），整机 OOM 风险由 `system_mem` 兜底；要看总量就把
  `mem_mode` 改成 `sum`。
- 历史曲线同时存合计与峰值（每个点 5 列），详情页走势图跟随当前口径，切口径不用清历史。
- 表格 CPU / 内存列显示的就是判定值，鼠标悬停可以看到峰值、合计、均值三个数。

### 实例数告警：比阈值更早发现「少了两个」

同一服务的实例数本身就是个指标。监控项里填 `expected_instances`（也可以用简写 `expect`）：

```json
"watch": [
  { "key": "runtime:java:/opt/pay/app.jar", "expected_instances": 20 }
]
```

- 实际数量与期望不一致就告警：标题是「`pay/app.jar` 实例不足 / 实例数超出」，正文写缺（多）几个；
- 少于一半或一个不剩判 `critical`，多了判 `warn`（多起来通常是发布没退旧实例）；
- 回到期望值立刻发恢复事件，并从活动告警里移除；
- 防抖用独立的 `thresholds.instance_sustain_seconds`（默认 15 秒）：滚动发布时实例数必然短暂变少，
  用 CPU 那套 4 秒防抖会每天产出误报。没填 `expected_instances` 的服务完全不参与判定。
- 表格「实例」列会显示成 `18/20`（少于期望标红，多于期望标黄），详情页也显示当前/期望。

### 多主机：告警 key 与历史都带 host 前缀

一个 Web 可以接多台采集器（每台一个 `pulse-collector`，都往同一个 `/api/ingest` 推）。两台机器
跑同一个 jar 是常态（`/opt/pay/app.jar` 在 6 台机器上各一份），所以主机必须进标识：

| 维度 | 单机时的样子 | 多机时的样子 |
| --- | --- | --- |
| 快照 | `snapshot.services[]` | `snapshot.host.name` 区分，`/api/snapshot?host=` 取指定机器 |
| 告警 key | `svc:runtime:java:/opt/pay/app.jar:cpu` | `web-01\|svc:runtime:java:/opt/pay/app.jar:cpu` |
| 历史键 | `runtime:java:/opt/pay/app.jar` | `web-01\|runtime:java:/opt/pay/app.jar`（整机是 `web-01\|__system__`） |
| 重启检测 | 一份 PID 基线 | 每台机器一份，A/B 交替推送不会被误判成重启 |
| 静音 | 一个开关 | 仍然全局：一次静音所有主机，解除时按主机分别补报 |

- 告警对象与事件都额外带 `host` 字段，浏览器通知的 `tag` 也用完整 key，多机器的同类告警不会互相顶掉。
- 面板顶栏出现主机下拉（只有一台机器时自动隐藏），选项上标「离线 / N 告警」；切换后表格、
  KPI、走势、告警记录、CSV 导出全部跟着切，选择记在 `localStorage`。
- 监控名单里的 `key` / `match` 规则对所有主机生效（同一个服务在多台机器上阈值一致才合理）；
  想只监控某台机器的某个服务，用 `key` 精确匹配即可 —— 各机器的告警是分开计的。
- 采集器 15 秒没推送，主机标为离线（下拉里灰显），最后一次数据仍可查看。

### 按业务线折叠（视图层，不动告警口径）

20 行平铺时信息密度最高，但业务线多了想看大盘，可以配 `groups`：

```json
"groups": [
  { "name": "支付线", "match": "/opt/pay/.*" },
  { "name": "风控线", "match": "/opt/risk/.*" }
]
```

也可以直接在「阈值与推送」面板的「业务线」区块里增删（组名 + 正则），不用手改 json：
每行右侧的「命中」是按当前服务列表实时估算的数量，口径与服务端一致（按配置顺序、先命中的优先，
匹配 key / 运行物 / 启动命令 / 展示名）；正则写错会标红并阻止保存，免得存进去一条永远不生效的规则。

列表右上角勾上「按业务线」后，每组一行组头（`N 个服务 · M 个实例 · CPU 合计 · 内存合计`），
点组头收起/展开；没命中任何分组的服务归到「未分组」并排在最后。分组只影响显示顺序与折叠状态，
告警判定、历史曲线、CSV 导出仍按服务 key，不受影响。没配 `groups` 时该开关是置灰的。

### 行内展开实例

多实例服务的服务名前有 ▸，点开就在行下方展开实例子表（PID / CPU / 内存 / 线程 / 端口 / 启动时间 /
启动命令，按 CPU 倒序），展开状态跟着排序走，收起后 DOM 也会被移除。单实例不显示这个入口——同样是
一个进程，点「详情」看得更全。

## 性能（本机 32 核 / 380 进程实测）

| 项 | 数值 |
| --- | --- |
| 单轮采集耗时 | **10–22 ms**（页面顶部「采集耗时」实时显示） |
| 采集器 CPU | ~1%（单核百分比） |
| Web 进程 CPU | ~0% |
| 内存 | 采集器 ~120 MB、Web ~110 MB（JVM 基线） |
| `/api/snapshot` | 10–16 ms（32 KB） |
| 前端渲染 | 表格增量更新，100+ 行约 1–2 ms |

对比 Python 版：采集耗时同一数量级（都走同一条 `NtQuerySystemInformation` 快路径），但 Java 版把「补全 exe/账户」和「端口扫描」彻底移出主循环——采样器线程只做一次系统调用，其余靠缓存。

## 与 psutil 数值对齐验证

同一时刻对比两条实现（本机）：

```
mem.total      Java 68334641152   psutil 68334641152   0.0%
mem.used       Java 24843390976   psutil 24802279424   0.2%
disk.total     Java 1023891820544 psutil 1023891820544 0.0%
net.recv_total Java 33192543040   psutil 33192546615   0.0%
net.sent_total Java 2925130370    psutil 2925132623    0.0%
```

踩过的坑（都已修，写在这里省的以后重犯）：

1. **`Memory.getInt()` 收的是相对偏移**，不是绝对地址——传 `nativeValue+offset` 会直接越界。
2. **`GetTokenInformation` / `LookupAccountSidW` 在 `advapi32`**，放 `kernel32` 会 `UnsatisfiedLinkError`；而且被 `catch(Throwable)` 吞掉后表现为「exe 也全空」。
3. **`GetIfTable2` 会把 WFP/QoS 过滤层当成同名网卡返回**，计数器与真实网卡完全相同，不去重流量会翻 4 倍。判据是 `InterfaceAndOperStatusFlags & 0x02`（FilterInterface）。
4. **`MIB_TCPROW_OWNER_PID` 的端口是网络字节序**，要 `((p & 0xFF) << 8) | ((p >> 8) & 0xFF)`。
5. JSON 里别写 `Infinity`（永久静音用 2100-01-01 哨兵），前端 `JSON.parse` 会直接抛错。
6. **Linux 端口只能靠 inode 关联**：`/proc/net/tcp` 给的是 socket inode，要遍历 `/proc/[pid]/fd` 里的 `socket:[inode]` 才能落到进程；这条路径对跨账户进程需要 root，非 root 时端口列会是空的（`ss -p` 同理）。

## 目录结构

```
pulse-monitor-java/
├── pom.xml                     父 POM（JDK 1.8 编译目标，模块聚合）
├── pulse-core/                 共享层：JSON、配置、告警引擎、HTTP 工具
│   └── io/pulse/core/          Json / Config / AlertEngine / M / Http
├── pulse-collector/            采集层
│   └── io/pulse/collector/     Win32(JNA) / WinProcessSource / LinuxProcessSource
│                               WinProbe / LinuxProbe / PortScanner / Enricher
│                               Engine / AgentServer / CollectorMain
├── pulse-web/                  Web 层
│   ├── io/pulse/web/           WebMain / Hub / SseHub
│   └── resources/static/       index.html / style.css / app.js / favicon.svg
├── deploy/                     systemd 单元（collector + web）
├── Dockerfile                  仅 Web 层进容器
├── build.cmd / start-*.cmd     Windows 双击脚本
├── start.sh                    Linux/macOS 一键（前台单进程）
├── start-linux.sh              Linux 单机一键（双层后台 + status/stop/restart）
├── start-web.sh                Linux 单进程启动（精简版）
└── .run/                       start-linux.sh 运行时生成：PID + 日志（已 gitignore）
```

## 部署

**Linux / 服务器**

两种选择，按需取一：

*方式一：单机一键脚本（推荐单机快速上手，无需 root）*

```bash
./start-linux.sh                 # 自动找 JDK 8 + 缺 jar 自动构建 + 后台拉起两层
./start-linux.sh status          # 看状态 / 健康检查
./start-linux.sh stop            # 停止
```

脚本默认 Web 监听 `0.0.0.0:8777`、Collector 推 `127.0.0.1:8777`，可用 `PULSE_HOST/PULSE_PORT/PULSE_TOKEN` 或命令行参数覆盖（见 `./start-linux.sh --help`）。**跨账户的端口 / 路径需要额外权限**：非 root 账户读不到其他账户进程的 `/proc/[pid]/fd` 与 `exe` 软链——要么用 root 运行，要么给采集器 `CAP_SYS_PTRACE`（`deploy/pulse-collector.service` 里已经加了 `AmbientCapabilities`）。进程以 nohup 后台驻留，PID/日志在 `.run/`；如需开机自启仍用下面的 systemd。

*方式二：systemd 服务（推荐服务器长期运行，需 root）*

```bash
mvn -DskipTests package
sudo mkdir -p /opt/pulse && sudo cp pulse-*/target/*.jar /opt/pulse/
sudo cp config.json /opt/pulse/
sudo cp deploy/pulse-*.service /etc/systemd/system/
sudo systemctl enable --now pulse-web pulse-collector
```

Web 用 `--host 0.0.0.0`，前面挂 Nginx 时记得关掉代理缓冲，否则 SSE 会被攒住：

```nginx
location / {
    proxy_pass http://127.0.0.1:8777;
    proxy_buffering off;
    proxy_read_timeout 3600s;
}
```

**Docker**：只跑 Web 层，采集器留在宿主机（容器看不到宿主机进程，`--pid=host` 也不跨命名空间读 Windows 计数器）。

```bash
docker build -t pulse-web:2.0 .
docker run -d -p 8777:8777 -v $(pwd)/data:/data pulse-web:2.0
java -jar pulse-collector.jar --push-to http://127.0.0.1:8777
```

**多主机**：每台机器跑一个采集器，指向同一个 Web：

```bash
java -jar pulse-collector.jar --push-to http://monitor.local:8777 --agent-host 0.0.0.0
```

Web 以最后收到的一台为主视图，`/api/health` 的 `hosts` 里能看到全部已接入主机。（当前 UI 还是单机视图，多主机切换是下一步。）

## 告警语义

- 单个服务 CPU 是**相对单核**百分比（100% = 占满 1 核，多线程可到 200%+），这样 60% 的阈值在 8 核和 64 核机器上含义一致；顶部卡片仍是整机占比。
- `sustain_seconds`：连续超标够时长才推送（默认 4s），避免瞬时抖动误报。
- `cooldown`：同一告警最短重复推送间隔（默认 60s）。
- 静音（定时 / 永久）：期间只采集不推送，被抑制的项记账；解除时补一条汇总并让仍超标的项立刻重推。
- 监控名单里的服务实例消失或换新时推「已退出 / 可能已重启」。
- 配了 `expected_instances` 的服务，实例数与期望不一致时推「实例不足 / 实例数超出」，防抖用
  `instance_sustain_seconds`（默认 15s），比阈值告警更早发现「悄悄挂了两个实例」。
- 多主机时告警 key 带 `<host>|` 前缀（如 `web-01|svc:...:cpu`），两台机器跑同一个 jar 的告警
  各自独立计数、独立冷却、独立恢复；静音仍是全局的。

## Linux 部署前检查清单

这台机器上跑过 Windows 版，换到 Linux 时先确认下面几项，能省掉大部分「部署完没数据」：

| 项 | 为什么 | 怎么做 |
| --- | --- | --- |
| 脚本是 LF | Windows 工作区检出时会被 `core.autocrlf` 转成 CRLF，`./start-linux.sh` 直接报 `bad interpreter: /usr/bin/env bash^M`；unit 文件也会解析异常 | 仓库已加 `.gitattributes`（`*.sh` / `*.service` 强制 LF）。**别用 zip/scp 拷工作区**，用 `git clone` 或 `git archive`；已拷过去的执行 `sed -i 's/\r$//' start-linux.sh deploy/*.service` |
| 配置目录可写 | `POST /api/config` 要写 `config.json`；`User=pulse` 而 `/opt/pulse` 属 root 时会静默失败（只在 stderr 留一行） | `chown -R pulse:pulse /opt/pulse`，或把 `--config` 指到 `/var/lib/pulse/config.json` |
| 主机名唯一 | 多机时 `(host, key)` 是主键，两台都叫 `localhost` / `unknown-host` 会互相覆盖 | `./start-linux.sh` 里加 `--host-name web-01`，或 unit 的 `ExecStart` 加同名参数 |
| 口令 | 默认 `--host 0.0.0.0` 且 `PULSE_TOKEN` 为空，面板和 `/api/config`（能改阈值、加静音）对全网开放 | 设 `PULSE_TOKEN`，或 `--host 127.0.0.1` + Nginx 反代；采集器 `8778` 同理，只放行内网 |
| 权限 | 端口 / exe 路径要靠 `/proc/<pid>/fd` 与 `exe` 软链 | root 运行，或 systemd 里 `AmbientCapabilities=CAP_SYS_PTRACE`（`deploy/pulse-collector.service` 已带） |
| 页大小 | ARM 服务器（RHEL/麒麟/aarch64）常见 64K 页，早期版本按 4K 算 RSS 会让内存少 16 倍 | 已改为从 `/proc/self` 反推页大小，无需配置；升级后确认面板内存列与 `ps` 量级一致 |

## 故障排查

| 现象 | 原因 / 处理 |
| --- | --- |
| 面板一直「等待采集数据」 | Web 没收到推送：确认采集器 `--push-to` 指向 Web 地址与端口，`curl :8777/api/health` 看 `has_data` |
| 顶栏没有主机下拉 | 只有一台采集器在推送时会自动隐藏；两台以上才出现 |
| 切换主机后某个主机 503 | 该机器还没推过第一帧：`/api/hosts` 里看它的 `ts` / `online`，或检查这台的采集器日志 |
| 两台机器同名服务只看到一台的告警 | 前端只会展示当前选中主机的告警；切到另一台看，或看 `/api/health` 的 `host_list[].alerts` |
| 服务详情里进程表为空 | 分离模式下 Web 要回连采集器的 `--agent-port`；跨机时采集器需 `--agent-host 0.0.0.0` 且防火墙放行 |
| 端口列全空 | Linux 下 `ss`/`/proc/[pid]/fd` 都要求权限：采集器需用 **root** 运行（或与目标服务同账户），否则只能看到自己账户进程的监听端口，stderr 会提示一次；容器内只能看到本命名空间的端口 |
| exe/账户列部分为空 | Windows 受保护进程需要管理员权限（和任务管理器一致）；Linux 跨账户读不到 `/proc/[pid]/exe` 时用 `cmdline` 首参数兜底，仍为空说明该进程属其他账户且当前非 root |
| 页面 SSE 断开 | 反向代理缓冲没关，见上面的 Nginx 配置 |
| 编译报「不支持 release/source 1.8」 | 请用 JDK 8 或更高版本执行 Maven，项目编译目标为 Java 8 |
| `./start-linux.sh` 报 `bad interpreter ... ^M` | 脚本被 Windows 换行污染，见上面「Linux 部署前检查清单」 |
| 两台机器的服务在面板里只剩一台 | 主机名撞了（都叫 `unknown-host` / `localhost`）：`curl :8777/api/hosts` 看 `host_list`，用 `--host-name` 区分 |
| 改了阈值重启后没保存 | `config.json` 所在目录对运行账户不可写，日志里有「配置写入失败」 |
| 内存数值比 `ps` 小一截 | 旧版本在 64K 页内核上按 4K 换算；升级到当前版本即可（会在启动时自动探测页大小） |


### 系统架构
```
┌──────────────────────────┐         HTTP POST /api/ingest         ┌──────────────────────────┐
│  pulse-collector         │  ───────────────────────────────▶    │  pulse-web               │
│  · NtQuerySystemInformation 枚举进程（一次 ~3ms）              │  · 配置（阈值/监控名单/静音）│
│  · GetSystemTimes / GlobalMemoryStatusEx / GetIfTable2        │  · 告警引擎（防抖/冷却/抑制）│
│  · GetExtendedTcpTable 端口映射                                │  · 5 分钟历史 + SSE 推送     │
│  · 异步补全 exe / 账户名                                        │  · 静态面板（原生 JS）       │
│  · 本地 8778 诊断端点（/snapshot、/detail）                     │  · /api/* 全部接口           │
└──────────────────────────┘                                       └──────────────────────────┘
        ↑ 每 15s 拉一次 /api/config，同步采样间隔与排除名单              ↑ 浏览器 SSE
```

拆分的收益：

- **采集器无状态**：不存配置、不算告警，可以原样拷到任意机器运行，多台机器推同一个 Web 就是多主机监控；
- **Web 不需要碰系统 API**：可以跑在容器里，采集器留在宿主机（容器看不到宿主机进程）；
- **单一事实来源**：阈值、监控名单、静音状态只在 Web 层，改一次对所有采集器生效；
- **单机也能一个进程跑**：`--embedded` 让 Web 内嵌采集器，保持原来的使用体验。
