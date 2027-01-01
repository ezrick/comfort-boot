# comfort-boot

大众 ID. 车机 **SW 2995** 的驾驶模式自动设置工具。每次点火时记录原厂驾驶模式，持续订阅 **驱动就绪（`VehicleStateDrivingReady`）**。首次就绪和此后每次从 `OFF` 或 `IDLE` 回到 `ON` 时，都按本次点火记录的模式恢复一次。等待就绪不设超时，不检测车速，也不额外倒计时。

| 点火时读到的模式 | 请求顺序 |
| --- | --- |
| 经济（EFFICIENCY） | 先请求舒适，间隔 300 毫秒再请求经济 |
| 运动（DYNAMIC） | 先请求舒适，间隔 300 毫秒再请求运动 |
| 舒适、个性化及其他有效模式 | 只请求一次舒适 |
| 未知 | 等待首次有效模式，再按上面的规则处理。始终未知则不发送请求 |

监听器随车机 Linux 启动，完成一次恢复后仍保持订阅。连续的 `ON` 通知不会重复触发，无效信号也不会重置触发状态。关闭点火至少 1 秒再点火时，重新记录驾驶模式。

> [!WARNING]
> 驱动就绪时工具会自动切换模式，可能早于起步。同一次点火内再次就绪时，也可能覆盖期间手动选择的模式。恢复经济或运动模式时，第二次请求不依赖第一次的响应或界面回读。若切换中断，车辆可能停留在舒适模式。请在驻车时安装和查看日志。

## 安装

适用于已配置 SSH 的 SW 2995 车机。安装器会校验原厂 HMI 文件，首次安装还要求 `/data/lge/wlan/hook.sh` 中已有 `smartlight-agl` 启动行。请先确认 Windows OpenSSH 能使用 `~/.ssh/id_ed25519` 连接已信任的 `root@10.173.189.1`。

1. 下载并解压完整仓库，保留 `out` 目录。使用预编译安装包无需安装 JDK。
2. 电脑连接车机热点，双击 [Install-Comfort.cmd](Install-Comfort.cmd)。看到 `SUCCESS` 表示自启动项已登记，安装过程不会切换模式。
3. 等车机 Linux 完整关机并重新启动一次。之后双击 [Check-Comfort.cmd](Check-Comfort.cmd)，确认输出含 `autostart=enabled`、`trigger=driving-ready-on` 和 `listening`。

**验证规则**　驻车时查看日志中的 `ready-trigger` 和同一 `cycle`、`round` 的 `dispatch`。点火时为经济应看到 `1 → 5`，运动应看到 `1 → 3`，其他有效模式应只有 `1`。接口返回值无法独立验证驱动 ECU 是否应用该模式。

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
| `profile` / `target` | 点火模式和最终目标。5 为经济，3 为运动，1 为舒适，0 为未知 |
| `cycle` / `round` | 点火序号及本次点火内的第几次就绪恢复 |
| `first-valid` | 点火时模式未知，随后首次获取的有效模式 |
| `driving-ready` / `drivingReady` | 驱动就绪状态。来源 `event` 表示原厂回调，`ignition` 和 `profile` 表示点火和模式首次有效时的状态快照 |
| `ready-trigger` / `elapsed_ms` | 本轮开始恢复模式，记录距点火的毫秒数 |
| `wait-profile` | 已就绪，仍在等有效驾驶模式 |
| `dispatch` / `request` / `sent_at_ms` | 请求尝试、请求模式和距点火的毫秒数 |
| `response` / `code` | 原厂请求返回码。只记录，不参与下一步判断 |
| `debounced` / `off_ms` | 过滤掉的点火跳变和关闭时长 |
| `ecu_verified=false` | 未独立验证驱动 ECU 状态 |

<details>
<summary>触发条件与故障排查</summary>

- 原厂 `VehicleStateIgnition` 管理每轮点火。冷启动时首次读到点火开启，或后续有效的关闭转开启信号，会创建新任务。熄火或点火信号失效会取消本轮。
- 启动时每 500 毫秒重试初始化，成功后订阅原厂驱动就绪事件，日常不轮询就绪状态。点火时已就绪的情况可直接触发。模式晚于就绪信号到达时，首次有效模式通知会重新检查就绪状态。
- 每次发送前复核点火和驱动就绪状态，不等待发送后的模式回读。两步之间若取消、熄火、失去驱动就绪、接口断开或任务排队至距首次请求 2 秒及以上，取消第二步，不补发。
- `no-run-this-boot` 表示本次 Linux 启动还没有新版监听记录。短暂熄火、仅重启 Android 或重连热点不会加载新版。原厂 HMI 进程单独重启后，需等车机 Linux 再次冷启动。
- 安装目录为 `/lge/app_rw/vw-comfort-boot`，首次修改启动脚本前会备份为 `hook.before`。日志达到 512 KiB 时轮换保留一份 `ignition.log.1`，持久化失败时临时写入 `/run/vw-comfort-restore/fallback.log`。

</details>

## 从源码构建

[build.ps1](build.ps1) 默认在 `D:\rick\tools\jdk-17*` 查找 JDK 17。请按本机环境调整路径，并自行提供匹配 SW 2995 的 `../ivi-analysis/hmi.jar`。仓库不包含原厂 HMI。

```powershell
.\comfort.ps1 prepare   # 编译、运行离线测试并生成 out/comfort.jar 和 out/install.sh
.\comfort.ps1 enable    # 从源码构建并安装到车机
```
