# 📦 Magisk / KernelSU 的 Box 模块

## ⚠️ 警告

对于设备、SD 卡或 SoC 的损坏，本项目概不负责。

**请确保配置文件不会造成流量循环，否则手机可能会不断重启。**

如果您不清楚如何配置此模块，建议使用以下应用程序：**ClashForAndroid、ClashMetaForAndroid、v2rayNG、Surfboard、SagerNet、AnXray、NekoBox、SFA** 等。

## 📦 安装
• 在 `Magisk/APatch/KernelSU` 管理器中安装模块 ZIP，然后重启。安装不下载内核；覆盖升级会保留已装内核和现有配置。
• 首次打开「概览」，按提示安装 Mihomo、添加订阅或导入已有配置，再启动代理。

### 内核更新
此模块包含以下内核：  
• [clash](https://github.com/Dreamacro/clash)（仓库已删除）  
• [clash.meta](https://github.com/MetaCubeX/mihomo)  
• [sing-box](https://github.com/SagerNet/sing-box)  
• [v2ray-core](https://github.com/v2fly/v2ray-core)  
• [Xray-core](https://github.com/XTLS/Xray-core)  
• [Hysteria](https://v2.hysteria.network/)

使用的内核由 `settings.ini` 中的 `bin_name` 指定，可设置为 `clash`、`sing-box`、`xray`、`v2fly` 或 `hysteria`（默认值为 `clash`）。对于 Clash，`xclash_option` 可选择默认的 `mihomo` 或 `premium`。
每个内核运行于 `/data/adb/box/bin/${bin_name}` 目录。其配置文件位于 `/data/adb/box` 下对应的目录中，例如 `clash/config.yaml`、`sing-box/config.json` 或 `hysteria/config.yaml`。请仅在 BFR 停止时编辑内核配置，并确保监听端口与 `settings.ini` 中的 `tproxy_port`（`9898`）和 `redir_port`（`9797`）一致。

请确保连接互联网后执行以下命令以更新内核文件：
```shell
su -c /data/adb/box/scripts/box.tool upkernel
```

如果您选择了 `clash` 或 `sing-box`，并且需要使用控制面板（dashboard），还需执行以下命令：
```shell
su -c /data/adb/box/scripts/box.tool upxui
```

也可以执行以下命令一次性更新所有文件（这可能会占用更多存储空间）：
```shell
su -c /data/adb/box/scripts/box.tool all
```

## ⚙️ 配置
**本模块提供的核心服务统称为 BFR。**  
您可以通过 Magisk/KernelSU 管理器启用或停用模块，从而实时启动或停止 BFR 服务，无需重启设备。服务启动可能需要几秒钟，停止则会立即生效。

### 核心配置
• 有关通过 `bin_name` 选择内核的信息，请参见“内核更新”部分。  
• 请根据需要自定义各内核的配置文件。脚本会检查配置是否有效，并将检查结果保存在 `/data/adb/box/run/runs.log`。  
• **提示：**`clash` 和 `sing-box` 均提供透明代理脚本。更多配置说明请参阅官方文档：[Clash](https://github.com/Dreamacro/clash/wiki/configuration)（master 分支已删除）和 [sing-box](https://sing-box.sagernet.org/configuration/outbound/)。

### 使用 Mihomo 纯 TUN

在「网络 → 代理模式与端口」选择 TUN，保存后重启服务。直接编辑 `settings.ini` 时，使用 `bin_name="clash"`、`xclash_option="mihomo"` 和 `network_mode="tun"`。

编辑源配置（默认 `clash/config.yaml`）即可。启动和热重载都会生成并校验 `clash/.box-runtime.yaml`，不要直接编辑它。若要沿用 YAML 中的应用过滤，保持模块默认的空黑名单。需要分开处理主用户与工作资料时，请在应用列表中指定用户 ID。

在「订阅 → 添加订阅」粘贴链接，点「添加并下载」。下载和校验成功后会自动加入列表，不切换当前代理配置。只有无法识别类型时才需要手动选择。

名称留空时，Box 依次尝试链接中的备注、服务端标题、下载文件名、配置名称和 Sub-Store 路径中的名称。都没有时会显示「我的订阅」并区分重名项。手动填写或编辑过的名称优先，更新不会改掉它。

切换到已下载的配置时，点订阅旁的「使用缓存」，然后在概览应用或启动代理。此操作不用重新下载；即使最近一次订阅更新失败，仍可使用此前验证过的缓存。

订阅更新成功后，不再使用的旧缓存会清理；内容没变就复用原文件。正在运行、待应用或手工档案引用的文件，要等不再使用时才清理。Box 不再自动保留历史配置。想保留某一版，可手动保存配置档案或导出备份。

要删除已保存的当前配置，先停止代理，再到「设置 → 当前配置」删除。要取消一次尚未应用的更改，在概览点「丢弃待应用配置」；这不会停止代理，也不会删除当前配置。订阅和手工档案分别在各自页面删除。

概览里的「验证配置」、内核页的「校验配置」和 `box.tool check` 都优先检查下次启动要用的待应用配置；没有待应用配置时才检查当前文件。验证不会启动代理或提交配置。

### 管理器退到后台后断网

如果打开 SukiSU 就恢复、切到后台又断网，先看概览中的进程状态。旧版从 WebUI 启动的 Mihomo 可能和管理器一起被冻结。这时 PID 和 TUN 网卡仍在，但 DNS 查询和本地控制面板都会超时。

升级后若提示内核已冻结或可能随管理器冻结，点「重启服务」。只重载订阅不会改变进程所属的组。新版在启动前将 Box 的启动脚本移出 Android 应用冻结组，再检查内核进程，无需关闭系统冻结功能。

复查时，先从 WebUI 启动服务，再切到后台。保持管理器在后台，从终端执行下面的命令，检查内核所属的冻结组、TUN 接口、路由和转发规则。看到 `OK` 后，另用浏览器打开网页，确认实际解析和连接也正常。

```shell
su -c '/data/adb/box/scripts/box.iptables check'
```

如果出现「转发检查繁忙」，说明其他进程正在修改防火墙，Box 重试后仍无法读取规则。此时无需重启，等下一次巡检或稍后刷新即可。若提示规则缺失，再查看「网络 → 网络与服务诊断」中的检查结果。

### 应用、进程和网络接口过滤
• 默认情况下，BFR 会代理所有 Android 用户的所有应用流量。  
• 应用过滤配置位于 `/data/adb/box/package.list.cfg`，而非 `settings.ini`。设置 `mode:blacklist`（默认值）可代理除列表中应用以外的所有应用；设置 `mode:whitelist` 则只代理列表中的应用。每行填写一个 Android 包名，也可在包名前加用户 ID，例如 `0:com.example.app`。  
• 若要让 BFR **代理除指定应用以外的所有应用**，请添加要排除的应用，例如：  
  ↳ **com.termux**  
  ↳ **org.telegram.messenger**  
• 若只想 **代理指定应用**，请使用 `mode:whitelist`，并添加要代理的应用：  
  ↳ **com.termux**  
  ↳ **org.telegram.messenger**  
> ⚠️ 若 Clash 使用 fake-IP 模式时配置了应用或 GID 过滤，或设置了接口 `ignore` 规则，BFR 会在启动时切换为 redir-host（适用于支持的网络模式）。

### 进程过滤
• 默认情况下，BFR 会对所有进程进行透明代理。  
• 在 `/data/adb/box/gid.list.cfg` 中填写要过滤的数字 GID（每行一个）。`package.list.cfg` 中的 `mode` 也决定这些 GID 是被排除还是被包含。Android 的 iptables 不支持按 PID 匹配。

### 更改代理模式
• 默认模式为 `tproxy`。在 `/data/adb/box/settings.ini` 中设置 `network_mode` 可选择以下模式：  
• `redirect`：重定向 TCP，UDP 直连。  
• `tproxy`：使用 TPROXY 代理 TCP 和 UDP。  
• `mixed`：重定向 TCP，通过 TUN 转发 UDP。  
• `enhance`：重定向 TCP，使用 TPROXY 代理 UDP。  
• `tun`：通过自动路由的 TUN 接口代理 TCP 和 UDP。  
• 各内核支持的模式不同：`xray` 和 `v2fly` 仅支持 `tproxy`；`hysteria` 支持 `redirect`、`tproxy` 和 `enhance`。`clash` 和 `sing-box` 支持其配置允许的模式。

### 配置网络接口过滤
• 默认情况下，BFR 会透明代理 `localhost` 和热点流量（包括 USB 网络共享）。  
• 网络接口过滤配置位于 `/data/adb/box/ap.list.cfg`。`allow <prefix>` 表示包含接口，`ignore <prefix>` 表示排除接口。默认允许的前缀包括 `ap+`、`wlan+`、`rndis+`、`swlan+`、`ncm+` 和 `eth+`。  
• 若要在连接 Wi-Fi 时绕过代理，请添加 `ignore wlan+`。若要代理热点流量，请确保热点接口前缀包含在 `allow` 列表中。MediaTek 设备的接口名称可能是 **ap+** 或 **wlan+**。  
• 可使用 `ifconfig` 命令查看 AP 接口名称。

### ctwap 系统 DNS 修复

打开「网络 → ctwap DNS」查看当前系统地址。输入首选 IPv4 和可选的备用 IPv4，点「保存并立即设置」，即使地址相同也会重新写入并回读确认。「仅保存」只更新以后补配使用的地址。默认值为 `223.5.5.5` 和 `119.29.29.29`。

默认网络为 ctwap、私人 DNS 已关闭且 Mihomo 纯 TUN 正常时，后台约每 30 秒复查一次，仅在系统 DNS 为空时补回。若 Android 在切换网络或关闭热点/USB 共享后把 `ip_forward` 重置为 `0`，后台巡检、`net.inotify` 和 `ctwap-dns.sh` 会在确认代理仍运行的前提下自动通过 `box.iptables repair-forwarding` 恢复转发，避免持续报异常或阻断 ctwap DNS 补配。运营商下发的 DNS 不会被覆盖。如果运营商没有下发 DNS，但系统中已有来源不明的地址，只有手动点「保存并替换 DNS」才会替换。此功能不修改 Mihomo 上游 DNS。此功能使用 Android 私有接口，原版注入工具仅在 OnePlus PKG110 / Android 16 验证。

在「网络 → Wi-Fi 与移动网络」中还支持勾选 `use_module_on_ctwap_only`（仅在 `ctwap` 移动网络下自动启动，切回 `ctnet` 等其他 APN 时自动停止）。

模块不修改 APN 数据库。重新建立移动网络后，若系统没有发出相应的网络变化通知，可在连接就绪后手动检查：

```shell
# 只检查，不修改
su -c 'sh /data/adb/box/scripts/ctwap-dns.sh --check'
# 满足条件时注入 DNS
su -c 'sh /data/adb/box/scripts/ctwap-dns.sh'
```

自动执行日志位于 `/data/adb/box/run/ctwap-dns.log`（含本地时间戳）。工具源码和重新编译方法见 [tools/ctwap-dns](../tools/ctwap-dns/README.md)。

### 定时更新 Geo 数据和订阅
在「订阅 → 计划与应用方式」选择订阅源、更新频率，以及是否同时更新 Geo。首次初始化时从 `settings.ini` 迁移旧计划，默认时间为每天 0、6、12、18 点。下列命令分别开启和关闭计划：
```shell
su -c /data/adb/box/scripts/box.service cron
su -c /data/adb/box/scripts/box.service kcron
```

## 模块管理 UI

在 SukiSU Ultra、KernelSU 或 APatch 的模块 UI 中打开 Box，使用“概览、订阅、网络、任务、设置”五个页面。页面依赖模块自带的 Android 后端，代理停止或离线时仍可保存本地设置，不需要安装额外 App、Python 或 Node。

- 「概览」直接展示当前网络类型与 `ctwap` 系统 DNS 状态（缺失时提供一键「立即补回 DNS」）、快捷重启/停止/切换配置，以及 Mihomo 最近错误日志提醒。
- 「网络 → 网络与服务诊断」提供四项分层并行网络测试（转发规则、系统 DNS、国内连通、海外连通，国内与海外分别并发探测多个高可用站点且互不连坐），根据结果直接给出下一步操作按钮（重启服务、修复 ctwap DNS、打开面板切换节点），并展示 Mihomo 活跃连接数与错误计数。
- 订阅支持添加、编辑、停用、删除，选择节点订阅集合或一个完整配置来源；保存地址不会启动代理。Mihomo 支持原生 YAML/JSON 与含 `proxies` 数组的节点订阅；sing-box 支持完整原生 JSON。
- 常驻后台按计划更新订阅。代理停止时仍能下载和验证，但只保存为待应用版本。重启或手动启动时才应用有效候选。
- 「任务」显示更新结果、失败原因和可执行的下一步，关闭页面后仍会继续执行。需要排障时，到「设置 → 日志与诊断」选择日志类型，支持关键字过滤、「仅看错误/警告」、一键复制、滚到底部和清空日志；后台日志与 `ctwap-dns.log` 均带人类可读本地时间戳。
- “网络”管理模式、端口、IPv6、应用范围（已选应用自动置顶，支持「仅看已选」与实时计数）、Wi-Fi/SSID 与仅 `ctwap` 策略、接口和 GID；保存后使用手动重启同时应用内核及转发规则。
- “设置”提供配置档案和编辑/导入、内核更新与回退、Geo 数据、面板更新、备份恢复、日志和脱敏诊断。内核维护前须停止代理；Hysteria 不提供未经验证的离线校验能力。
- 模块列表一键操作按钮（`action.sh`）启停后会输出当前运行状态、生效模式、当前网络及 `ctwap` DNS 检查摘要。
- Mihomo 配置和订阅解析器已内置，模块管理后端要求 Android 8 及以上。完整备份包含敏感链接，请妥善保管。
- 升级自动保留旧设置、订阅元数据、档案及过滤列表，迁移期间暂停后台任务；旧 cron 订阅设置迁移为独立计划，不自动开启此前关闭的功能。

## ▶️ 启动与停止
### 后台在线，为什么代理还没启动？

“后台在线”表示 Box 可以接收命令、检查内核状态和执行更新计划。“代理运行中”才表示内核正在运行且网络检查通过。模块启用时，开机会启动 Box 后台。关闭「自动启动代理」或点「停止代理」不会关闭后台。

WebUI 通过本机 Unix 套接字把命令交给后台。后台调用服务脚本启动 Mihomo、加载转发规则，并在收到网络变化通知时复查 ctwap DNS。关闭页面不会取消已接收的任务。后台约每 30 秒检查一次代理状态，检查结果可在「网络 → 网络与服务诊断」中查看。健康检查用于报告异常，不会把你手动停止的代理重新拉起。

若概览显示后台离线，点「恢复后台」，或执行下面的命令。恢复后台本身不会启动代理。若要同时关闭后台与代理，请在管理器中停用模块。

```shell
su -c '/data/adb/box/scripts/box.api daemon-start'
```

### 自动启动开关
在 `/data/adb/box/settings.ini` 中设置 `auto_start=false`，可关闭开机和网络变化触发的自动启动，默认值为 `true`。也可以使用以下命令：

```shell
su -c 'sbfr autostart off'
su -c 'sbfr autostart on'
su -c 'sbfr autostart status'
```

如果找不到 `sbfr`，使用 `/data/adb/box/scripts/box.tool autostart off`（或 `on`、`status`）。保存开关只修改启动偏好，不改变当前服务状态。关闭后仍可使用启动命令和模块操作按钮；如果启用了网络停止策略，它仍可能停止手动启动的服务。

`manager_service_control=true` 独立控制“在管理器中启用模块时立即启动服务”的联动。停用或卸载模块始终停止服务。KernelSU/APatch 的模块页面提供自动启动开关、服务控制和内核面板入口，代理停止时也能打开控制页；Magisk 可使用配置文件、命令行或模块操作按钮。

更新时会单独保留启动偏好，即使跳过恢复其余配置也不会丢失。旧 `/data/adb/box/manual` 会迁移为关闭自动启动和管理器启用联动；仅覆盖脚本时，旧文件仅为缺少的新键提供默认值，已有新键优先。

### 启动与停止服务脚本
日常使用 `su -c 'sbfr start'` 和 `su -c 'sbfr stop'`，由后台统一处理。排障时可绕过后台直接调用底层脚本，按下面的顺序执行完整的两步。单独运行 `box.service start` 只启动进程，转发检查通过后才会提交待应用配置。

• BFR 服务脚本：`/data/adb/box/scripts/box.service`  
• BFR iptables 脚本：`/data/adb/box/scripts/box.iptables`  
```shell
# 启动 BFR
su -c /data/adb/box/scripts/box.service start && su -c /data/adb/box/scripts/box.iptables enable

# 停止 BFR
su -c /data/adb/box/scripts/box.iptables disable && su -c /data/adb/box/scripts/box.service stop
```

## Geo 数据与订阅更新
使用以下命令同时更新订阅和 Geo 数据库：
```shell
su -c /data/adb/box/scripts/box.tool geosub
```

也可以分别更新：  
### 更新订阅（仅支持 Clash）
```shell
su -c /data/adb/box/scripts/box.tool subs
```

### 更新 Geo 数据库
```shell
su -c /data/adb/box/scripts/box.tool geox
```

## 📘 补充说明
• IPv6（`ipv6`）和基于网络状态的服务控制默认关闭。通过 cgroup 限制内存、CPU 和 I/O 的功能也默认关闭。  
• 修改内核配置文件时，请确保其中与 TPROXY 相关的设置和 `/data/adb/box/settings.ini` 中的定义一致。  
• 若设备拥有公网 IP，可将其加入 `/data/adb/box/scripts/box.iptables` 中的内部网络，以避免流量循环。  
• BFR 日志保存在 **/data/adb/box/run** 目录中。

运行以下命令可查看其他使用说明：
```shell
su -c /data/adb/box/scripts/box.tool
# usage: {check|memcg|cpuset|blkio|bond0|bond1|geosub|geox|subs|upkernel|upxui|upyq|upcurl|reload|webroot|all}
su -c /data/adb/box/scripts/box.service
# usage: $0 {start|stop|restart|status|cron|kcron}
su -c /data/adb/box/scripts/box.iptables
# usage: $0 {enable|disable|renew}
```

## 🗑️ 卸载
• 通过 Magisk/KernelSU 管理器卸载模块时，也会删除 `/data/adb/service.d/box_service.sh` 和 `/data/adb/box` 目录。  
• 若要手动删除 BFR 数据，请运行以下命令：
```shell
su -c rm -rf /data/adb/box
su -c rm -rf /data/adb/service.d/box_service.sh
su -c rm -rf /data/adb/modules/box_for_root
```
