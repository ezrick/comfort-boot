# SW 2995 启动后重发舒适模式

用于处理车辆重新上电后，实际驾驶模式已恢复舒适，中控仍显示上次模式的问题。每次车机 Linux 冷启动最多向原厂接口发送一次舒适模式。当前已经显示或读到舒适时也会发送。全程只请求舒适，不会先切到运动等其他模式。

## 安装与撤销

电脑连接车机热点，使用本项目已配置并信任的 SSH 连接。驻车时双击 `Install-Comfort.cmd`，它通过 Windows OpenSSH 发送预编译的 `out/install.sh`。出现 `SUCCESS` 表示已核对车端文件、启动项和当前启动 ID。安装记录保存在同目录的 `install-result.log`。修改源码后运行 `.\comfort.ps1 prepare` 更新离线包。也可在本目录打开 PowerShell，执行检查和安装。

```powershell
.\comfort.ps1 check
.\comfort.ps1 enable
```

安装只登记下一次启动任务。第一次实车验证建议在安全驻车状态下，先记录上次选择的非舒适模式，等车机完整关机并重新启动。Android 启动后保持车辆静止、点火开启，打开原厂驾驶模式页面核对选中项。切换到其他模式后应能保持。电脑重新连上车机后，双击 `Check-Comfort.cmd` 只读核对车端文件和本次启动结果，记录见 `boot-result.log`。下面两条命令分别用于查看结果、取消自启动。

```powershell
.\comfort.ps1 status
.\comfort.ps1 disable
```

启用使用原有 /data/lge/wlan/hook.sh 中的 smartlight-agl 启动行定位插入点。首次修改前备份到 /lge/app_rw/vw-comfort-boot/hook.before。禁用仅移除本项目的启动行，保留安装文件。独立于 CarLife、手机和 ADB。源码目录启用时会用本机 JDK 17 编译并运行离线测试。发布包直接使用编译好的 JAR。

## 触发和结果

- 以 Linux 的启动 ID 和 /run 目录去重。WLAN 重启、仅 Android 重启、睡眠唤醒都不会再次触发。启动后 240 秒内等候原厂 HMI 和 Android。
- 读取车机本地 ViWi 的 `http://[::1]:49703/androidcontrol/informations/`，间隔一秒连续两次看到 Android 的 `androidState=running` 才加载任务。这里使用的是原车上报的运行状态，未经实车比对 Android 的 BOOT_COMPLETED 广播时刻。
- 加载后最多等待 20 秒，且不超过开机 240 秒。要求点火、静止、原厂模式列表中舒适可用，条件稳定一秒后调用 `CarDrivingModeAPI.Requests.setCurrentProfile`，目标为 `CharismaProfiles.COMFORT`。检测到移动或等待时改至其他非舒适模式，本轮退出。当前模式变为舒适仍重发一次。
- 发送后最多回读四秒。没有确认也不重试。日志位于 /run/vw-comfort-boot，随 Linux 重启清除。

| 状态 | 含义 |
| --- | --- |
| waiting-for-android | 等待原车报告 Android 正在运行 |
| resent | 原来就是舒适，原厂接口返回成功且读值仍为舒适 |
| confirmed | 原来是其他模式，发送后回读到舒适 |
| unconfirmed、rejected-or-error | 无法确认或原厂请求报错，查看 sent 和 response |
| moving、profile-changed、skipped-wait-* | 检测到车辆移动、模式被改变或条件未就绪 |

`sent=true` 表示已经尝试调用。原厂响应成功和模式回读均不能证明中控实际重绘。若看到 `resent` 但界面仍停在上次模式，需要在实车上核对原厂状态更新事件。当前只完成离线测试。
