# comfort-boot

大众 ID. 车机 **SW 2995** 的驾驶模式自动设置工具。每次点火时记录原厂驾驶模式，收到本轮首次 **车速大于 1 km/h** 的有效通知时执行一次。车速为 0 或 1 km/h 时不触发。无须等待驱动就绪或额外倒计时。

| 点火时读到的模式 | 请求顺序 |
| --- | --- |
| 经济（EFFICIENCY） | 先请求舒适，间隔 300 毫秒再请求经济 |
| 舒适、运动、个性化及其他有效模式 | 只请求一次舒适 |
| 未知 | 取本次点火后首次有效模式。触发时仍未知则跳过本轮 |

监听器随车机 Linux 启动。加载后，关闭点火至少 1 秒再点火可开启新一轮。连续点火通知、短于 1 秒的关闭跳变和同一轮内反复起停均不触发新一轮。

> [!WARNING]
> 工具会在车辆起步后自动切换模式，可能覆盖手动选择。经济模式的第二次请求不依赖第一次的响应或界面回读。若切换中断，车辆可能停留在舒适模式。请在驻车时安装和查看日志。

## 安装

适用于已配置 SSH 的 SW 2995 车机。安装器会校验原厂 HMI 文件，首次安装还要求 `/data/lge/wlan/hook.sh` 中已有 `smartlight-agl` 启动行。请先确认 Windows OpenSSH 能使用 `~/.ssh/id_ed25519` 连接已信任的 `root@10.173.189.1`。

1. 下载并解压完整仓库，保留 `out` 目录。使用预编译安装包无需安装 JDK。
2. 电脑连接车机热点，双击 [Install-Comfort.cmd](Install-Comfort.cmd)。看到 `SUCCESS` 表示自启动项已登记，安装过程不会切换模式。
3. 等车机 Linux 完整关机并重新启动一次。之后双击 [Check-Comfort.cmd](Check-Comfort.cmd)，确认输出含 `autostart=enabled`、`trigger=speed-gt-1kmh` 和 `listening`。

**验证规则**　正常行程结束并停稳后，查看日志中的 `speed-trigger` 和同一 `cycle` 的 `dispatch`。点火时为经济应出现 1、5 两次请求，其他有效模式应只有 1。接口返回值无法独立验证驱动 ECU 是否应用该模式。

## 查看状态与停用

在项目目录打开 PowerShell，按需运行以下命令。

```powershell
.\comfort.ps1 check     # 只读检查车机兼容性
.\comfort.ps1 status    # 查看监听状态和最近 10 条日志
.\comfort.ps1 disable   # 停止监听并移除自启动项，保留安装文件和日志
```

双击安装和检查脚本分别会在电脑上生成 `install-result.log` 和 `boot-result.log`。车端日志保存在 `/lge/app_rw/vw-comfort-boot/ignition.log`，使用 UTC 时间，跨重启保留。

| 日志字段 | 含义 |
| --- | --- |
| `profile` / `target` | 点火模式和最终目标。5 为经济，1 为舒适，0 为未知 |
| `first-valid` | 点火时模式未知，随后首次获取的有效模式 |
| `speed-trigger` / `speed_kmh` | 触发事件及当时车速。点火快照中的 -1 表示无有效车速 |
| `dispatch` / `request` / `sent_at_ms` | 请求尝试、请求模式和距点火的毫秒数 |
| `response` / `code` | 原厂请求返回码。只记录，不参与下一步判断 |
| `debounced` / `off_ms` | 过滤掉的点火跳变和关闭时长 |
| `ecu_verified=false` | 未独立验证驱动 ECU 状态 |

<details>
<summary>触发条件与故障排查</summary>

- 原厂 `VehicleStateIgnition` 管理每轮点火。冷启动时首次读到点火开启，或后续有效的关闭转开启信号，会创建新任务。熄火或点火信号失效会取消本轮。
- 使用行车电脑的 `CurrentSpeedInteger` 车速事件。按 km/h 判断，英里制换算后使用。忽略无效值、未知单位和超出仪表范围的读数。仅记录点火瞬间的缓存车速，等待后续车速事件触发。
- 驾驶模式由原厂接口处理。无额外模式可用性、驱动就绪或发送后回读判断。每步只请求一次。两步之间若取消、熄火、接口断开或任务排队至距首次请求 2 秒及以上，取消第二步，不补发。
- `no-run-this-boot` 表示本次 Linux 启动还没有新版监听记录。短暂熄火、仅重启 Android 或重连热点不会加载新版。原厂 HMI 进程单独重启后，需等车机 Linux 再次冷启动。
- 安装目录为 `/lge/app_rw/vw-comfort-boot`，首次修改启动脚本前会备份为 `hook.before`。日志达到 512 KiB 时轮换保留一份 `ignition.log.1`，持久化失败时临时写入 `/run/vw-comfort-restore/fallback.log`。

</details>

## 从源码构建

[build.ps1](build.ps1) 默认在 `D:\rick\tools\jdk-17*` 查找 JDK 17。请按本机环境调整路径，并自行提供匹配 SW 2995 的 `../ivi-analysis/hmi.jar`。仓库不包含原厂 HMI。

```powershell
.\comfort.ps1 prepare   # 编译、运行离线测试并生成 out/comfort.jar 和 out/install.sh
.\comfort.ps1 enable    # 从源码构建并安装到车机
```
