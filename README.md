# comfort-boot

大众 ID. 车机 **SW 2995** 的驾驶模式自动设置工具。车辆重新上电后，中控有时会保留上次的模式显示。comfort-boot 在收到点火信号时读取原厂驾驶模式，**1 秒后向原厂接口发送一次请求**。

| 点火时读到的模式 | 请求的模式 |
| --- | --- |
| 经济（EFFICIENCY） | 重新设置经济 |
| 舒适（COMFORT） | 重新设置舒适 |
| 运动、个性化及其他有效模式 | 恢复舒适 |

监听器随车机 Linux 启动。加载后，每次重新点火都能触发，无需重启车机。重复的点火通知不会重复执行。

> [!WARNING]
> 本工具会自动改变车辆的驾驶模式，**不检测车速或静止状态**，行驶中也可能切换。点火后前 3 秒内的手动选择可能被覆盖。请在驻车状态下安装和验证。

## 安装

适用于已配置 SSH 的 SW 2995 车机。安装器会校验原厂 HMI 文件，首次安装还要求 `/data/lge/wlan/hook.sh` 中已有 `smartlight-agl` 启动行。请先确认 Windows OpenSSH 能使用 `~/.ssh/id_ed25519` 连接已信任的 `root@10.173.189.1`。

1. 下载并解压完整仓库，保留 `out` 目录。使用预编译安装包无需安装 JDK。
2. 电脑连接车机热点，双击 [Install-Comfort.cmd](Install-Comfort.cmd)。看到 `SUCCESS` 表示自启动项已登记，安装过程不会切换模式。
3. 等车机 Linux 完整关机并重新启动一次。之后双击 [Check-Comfort.cmd](Check-Comfort.cmd)，确认输出含 `autostart=enabled`、`trigger=ignition+1s` 和 `listening`。

**验证规则**　分别在经济和运动模式下关闭点火，再重新点火。每轮等待约 8 秒，核对中控选中项及日志。前者应保持经济，后者应恢复舒适。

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
| `profile` / `target` | 点火时读取的模式和本轮目标模式。编号 5 为经济，1 为舒适 |
| `before_request` | 发送前再次读到的模式，不改变已选目标 |
| `sent` / `sent_at_ms` | 是否尝试发送、从点火到发送的毫秒数。未发送时为 -1 |
| `confirmed` / `resent` | 已回读到目标模式，或原本就是目标模式且重发成功 |

<details>
<summary>触发条件与故障排查</summary>

- 监听器订阅原厂 `VehicleStateIgnition`。车机冷启动时首次读到开启，或随后收到关闭转开启信号，都会开始计时。等待期间熄火或点火信号失效会取消本轮。
- 点火瞬间读不到模式时，日志标记为 `UNKNOWN`，随后用首次有效读数确定目标，并记录 `first-valid`。原厂接口最迟等到点火后第 3 秒，超时或目标不可用时跳过，不请求其他模式。
- 每轮最多发送一次，随后最多回读 4 秒，不重试。`readback-target` 表示发送前模式未知，随后读到了目标。`unconfirmed` 表示未确认，`rejected-or-error` 表示接口报错。回读结果不能证明中控已经刷新。
- `no-run-this-boot` 表示本次 Linux 启动还没有监听记录。仅重启 Android 或重连热点不会加载新版。原厂 HMI 进程单独重启后，需等车机 Linux 再次冷启动。
- 首次从旧版迁移时，若已停用旧监听器且本次 Linux 启动尚未加载新版，可在车端安装目录执行 `/bin/sh boot.sh watch`。当前状态仅记为 `baseline`，下次重新点火才触发。
- 安装目录为 `/lge/app_rw/vw-comfort-boot`，首次修改启动脚本前会备份为 `hook.before`。日志达到 512 KiB 时轮换保留一份 `ignition.log.1`，持久化失败时临时写入 `/run/vw-comfort-profiles/fallback.log`。

</details>

## 从源码构建

[build.ps1](build.ps1) 默认在 `D:\rick\tools\jdk-17*` 查找 JDK 17。请按本机环境调整路径，并自行提供匹配 SW 2995 的 `../ivi-analysis/hmi.jar`。仓库不包含原厂 HMI。

```powershell
.\comfort.ps1 prepare   # 编译、运行离线测试并生成 out/comfort.jar 和 out/install.sh
.\comfort.ps1 enable    # 从源码构建并安装到车机
```
