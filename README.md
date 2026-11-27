# Pulse · Java 版（采集器 + Web 两层）

本机服务状态监控：实时展示每个服务的 CPU / 内存 / 线程 / 监听端口，指标超阈值时在页面内推送告警。

这是 Python 单文件版（`../pulse-monitor`）的 Java 重写版，**按职责拆成两个可独立部署的进程**：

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
| `--host` | `127.0.0.1` | 监听地址，服务器上用 `0.0.0.0` |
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
| `--agent-host` | `127.0.0.1` | 诊断端点绑定地址（跨机代理时用 `0.0.0.0`） |
| `--interval` | `2` | 初始采样间隔，推模式下会被 Web 配置覆盖 |
| `--token` | 空 | 与 Web 一致时自动带 `x-token` |
| `--once` | — | 只采一次并打印 JSON，排查用 |

## 接口

与 Python 版保持**完全一致的 JSON 契约**，所以前端 `index.html / app.js / style.css` 一行没改（只把页脚的 “Python x.y” 改成读 `host.runtime`）。

| 方法 | 路径 | 说明 |
| --- | --- | --- |
| GET | `/api/health` | 存活、采集源、SSE 连接数、已接入主机 |
| GET | `/api/snapshot` | 完整快照（服务、系统指标、告警、事件、阈值、静音） |
| GET | `/api/stream` | SSE，默认 `retry: 2000`，15s 心跳 |
| GET | `/api/history?name=__system__&limit=180` | 历史点；服务名为具体服务 |
| GET | `/api/service?name=` | 服务详情 + 每个实例的 CPU/内存/线程/端口/路径 |
| GET/POST | `/api/config` | 读 / 深合并写配置 |
| POST | `/api/watch` | 加入监控 `{"name":"java.exe","cpu":40,"mem_mb":800}` |
| DELETE | `/api/watch/{name}` | 移出监控 |
| POST | `/api/mute` | `{"minutes":15}` / `{"minutes":0}` / `{"forever":true}` |
| POST | `/api/ingest` | 采集器推送入口（Web 内部使用） |
| GET | `:8778/snapshot`、`/detail?name=`、`/health` | 采集器诊断端点 |

## 数据是怎么来的

| 指标 | Windows 实现 | Linux 实现 |
| --- | --- | --- |
| 进程列表 | `NtQuerySystemInformation(SystemProcessInformation)`，一次调用拿 PID/线程数/工作集/User+Kernel 时间/创建时间/会话 | 扫 `/proc/[pid]/stat` |
| CPU% | 两次采样 `UserTime+KernelTime` 增量 ÷ 墙钟时间 ×100（相对单核，可到 100×N） | `utime+stime` jiffies 增量 |
| 系统 CPU | `GetSystemTimes` 增量；每核用 `SystemProcessorPerformanceInformation` | `/proc/stat` |
| 内存 / 交换 | `GlobalMemoryStatusEx`（交换 = pagefile − 物理内存） | `/proc/meminfo` |
| 磁盘 | `File.getTotalSpace/getUsableSpace` | 同上 |
| 网络累计/速率 | `GetIfTable2` 的 64 位 `InOctets/OutOctets` | `/proc/net/dev` |
| 监听端口 | `GetExtendedTcpTable(TCP_TABLE_OWNER_PID_LISTENER)` | 暂不采集（UI 显示为空） |
| exe / 账户 | `OpenProcess` + `QueryFullProcessImageNameW`；token + `LookupAccountSidW` | 仅 Linux 内部字段可推断，暂不采集 |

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

脚本默认 Web 监听 `0.0.0.0:8777`、Collector 推 `127.0.0.1:8777`，可用 `PULSE_HOST/PULSE_PORT/PULSE_TOKEN` 或命令行参数覆盖（见 `./start-linux.sh --help`）。进程以 nohup 后台驻留，PID/日志在 `.run/`；如需开机自启仍用下面的 systemd。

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

## 故障排查

| 现象 | 原因 / 处理 |
| --- | --- |
| 面板一直「等待采集数据」 | Web 没收到推送：确认采集器 `--push-to` 指向 Web 地址与端口，`curl :8777/api/health` 看 `has_data` |
| 服务详情里进程表为空 | 分离模式下 Web 要回连采集器的 `--agent-port`；跨机时采集器需 `--agent-host 0.0.0.0` 且防火墙放行 |
| 端口列全空 | Linux 采集器暂未实现端口映射；Windows 需非管理员即可读 TCP 表 |
| exe/账户列部分为空 | 受保护进程需要管理员权限，和任务管理器表现一致 |
| 页面 SSE 断开 | 反向代理缓冲没关，见上面的 Nginx 配置 |
| 编译报「不支持 release/source 1.8」 | 请用 JDK 8 或更高版本执行 Maven，项目编译目标为 Java 8 |
