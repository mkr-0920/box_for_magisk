# Box for Root

[![ID](https://img.shields.io/badge/id-blue.svg?style=for-the-badge)](docs/index_id.md) [![EN](https://img.shields.io/badge/en-blue.svg?style=for-the-badge)](docs/index_en.md) [![ZH](https://img.shields.io/badge/zh-blue.svg?style=for-the-badge)](docs/index_zh.md)

<h1 align="center">
  <img src="https://github.com/taamarin/box_for_magisk/blob/master/docs/box.svg" alt="BOX" width="200">
  <br>BOX<br>
</h1>
<h4 align="center">Transparent Proxy for Android (Root)</h4>

<div align="center">
  <a href="https://github.com/taamarin/box_for_magisk/releases">
    <img src="https://img.shields.io/github/downloads/taamarin/box_for_magisk/total.svg?style=for-the-badge" alt="Releases">
  </a>
  <a href="#">
    <img src="https://img.shields.io/badge/Android-3DDC84?style=for-the-badge&logo=android&logoColor=white" alt="Android">
  </a>
</div>

## Introduction
`Box for Root` (BFR) is a [Magisk](https://github.com/topjohnwu/Magisk), [KernelSU](https://github.com/tiann/KernelSU), and [APatch](https://github.com/bmax121/APatch) module for running transparent proxies on rooted Android devices. It supports Clash/Mihomo, `sing-box`, `v2fly`, `xray`, and `hysteria`.

## Features
- Multiple proxy cores and network modes, with configurable app and process filtering.
- Automatic service start after boot, resident local daemon, and module WebUI / CLI / action button control with live status summaries.
- Optional network-state controls (including `ctwap`-only mobile startup), automatic `ctwap` system DNS & `ip_forward` recovery, layered multi-target diagnostics, scheduled updates, and cgroup resource limits.

## Installation
Download a release ZIP and install it from the Magisk, KernelSU, or APatch manager. Recovery installation is not supported. KernelSU versions below version code `10670` are not supported.

Installation does not download or upgrade proxy cores. Reboot, then open Box and follow the next action in Overview. If your manager does not support the module UI, run `su -c 'sbfr t upkernel'` to install the chosen core and edit its configuration before starting the proxy.

Upgrades keep existing binaries, settings, subscriptions, profiles, filters and backups. Box pauses background tasks during migration.

## Apk Manager
You can use the **BFR Manager** app (optional) to manage Box for Root on your device.
[Download BFR Manager](https://t.me/nothing_taamarin)
> ⚠️ If you receive continuous notifications, open Magisk Manager, navigate to SuperUser, search for `BoxForRoot`, and disable logs and notifications.

## Files and Configuration
- Module files: `/data/adb/modules/box_for_root`
- Persistent data, scripts, and proxy-core configurations: `/data/adb/box`
- Main settings: `/data/adb/box/settings.ini`
- Runtime logs and state: `/data/adb/box/run`

The selected core is set by `bin_name` in `settings.ini` (`clash`, `sing-box`, `xray`, `v2fly`, or `hysteria`). Its executable is stored in `/data/adb/box/bin`; its configuration is in the matching directory under `/data/adb/box` (for example, `/data/adb/box/clash/config.yaml`). Edit configuration files only while BFR is stopped, and keep their proxy listener ports consistent with `settings.ini`.

### Network modes
Set `network_mode` in `settings.ini` to one of the following:

| Mode | Traffic handling |
| --- | --- |
| `redirect` | Redirect TCP; UDP is direct |
| `tproxy` | TProxy for TCP and UDP |
| `mixed` | Redirect TCP and route UDP through TUN |
| `enhance` | Redirect TCP and TProxy UDP |
| `tun` | Route TCP and UDP through an auto-routed TUN interface |

Supported modes depend on the selected core. `xray` and `v2fly` require `tproxy`; `hysteria` supports `redirect`, `tproxy`, and `enhance`. `clash` and `sing-box` support the modes their configurations provide. `tun` mode is available for `clash` and `sing-box`.

### App, process, and interface filters
- `/data/adb/box/package.list.cfg` controls app filtering. Choose `mode:blacklist` (the default) to proxy all apps except listed packages, or `mode:whitelist` to proxy only listed packages. Add one Android package name per line; a user ID can optionally prefix a package (for example, `0:com.example.app`).
- `/data/adb/box/gid.list.cfg` contains numeric group IDs (GIDs) for process filtering. The mode in `package.list.cfg` also determines whether listed GIDs are excluded or included.
- `/data/adb/box/ap.list.cfg` controls network interfaces. `allow <prefix>` includes an interface and `ignore <prefix>` excludes one. The default allow-list includes `ap+`, `wlan+`, `rndis+`, `swlan+`, `ncm+`, and `eth+`.

When package or GID filters, or an `ignore` interface rule, are configured while Clash uses fake-IP mode, BFR switches to redir-host at startup for supported network modes.

### Optional settings
IPv6 support, network-state service control, and cgroup resource limits are disabled by default. To enable them, edit `settings.ini` while BFR is stopped:
- Network-state service control: `enable_network_service_control`, `use_module_on_wifi_disconnect`, `use_module_on_ctwap_only` (start only on `ctwap` mobile APN and stop on other mobile APNs), `use_module_on_wifi`, and the SSID matching options.
- Resource limits: `cgroup_memcg` / `memcg_limit`, `cgroup_cpuset` / `allow_cpu`, and `cgroup_blkio` / `weight`.
- IPv6 support: `ipv6`.
- Configure subscription and Geo updates in **Subscriptions → Schedule**. The initial schedule is imported from `settings.ini` and defaults to `0 0,6,12,18 * * *` (four times daily).

## Manage Service Start/Stop
When the module is enabled, Android starts the Box daemon at boot. The WebUI sends local commands to that process. Closing the manager does not cancel an accepted command. The daemon manages core startup, forwarding, network changes, scheduled updates and health checks. It does not open a TCP management port.

Stopping the proxy leaves the daemon available for scheduled updates. Disabling the module stops both. If the daemon is offline, use the recovery button on Overview or run `su -c '/data/adb/box/scripts/box.api daemon-start'`. Recovery alone does not start the proxy.

Use the WebUI or the installed `sbfr` command to control the proxy:

```bash
su -c 'sbfr start'
su -c 'sbfr stop'
su -c 'sbfr help'
```

The following low-level commands bypass the daemon's command queue. Reserve them for troubleshooting and run both steps:
```bash
su -c /data/adb/box/scripts/box.service start && su -c /data/adb/box/scripts/box.iptables enable
su -c /data/adb/box/scripts/box.iptables disable && su -c /data/adb/box/scripts/box.service stop
```

Automatic startup is an explicit setting in `/data/adb/box/settings.ini`: `auto_start=true` (default) or `auto_start=false`. It controls boot and network-triggered starts, while manual starts remain available. Change it using:

```bash
su -c 'sbfr autostart off'
su -c 'sbfr autostart on'
su -c 'sbfr autostart status'
```

If `sbfr` is not on your PATH, use `/data/adb/box/scripts/box.tool autostart off|on|status`. Saving this preference does not start or stop the current service. Network stop policies, if enabled, still apply to manually started services.

The independent `manager_service_control=true` setting allows enabling the module in the manager to start it immediately. Disabling or removing the module always stops its service. The module action button (`action.sh`) toggles the service and prints the live service state, active mode, network type/APN, and `ctwap` DNS check summary.

SukiSU Ultra/KernelSU/APatch's module UI provides five settings-style pages: Overview, Subscriptions, Network, Tasks and Settings. It works while the proxy is stopped. Features include:
- **Overview**: live network & `ctwap` DNS status (with one-tap DNS recovery when missing), quick restart/stop/profile switching, and recent Mihomo error alerts.
- **Diagnostics & Logs**: layered multi-target connection test (forwarding rules, system DNS, domestic HTTPS, and overseas HTTPS in parallel with guided next actions), Mihomo active connection telemetry, human-readable timestamps for daemon/`ctwap` logs, and log search, error-only filtering, copy, scroll-to-bottom, and clear tools.
- **Management**: subscription CRUD, scheduled updates, durable task results, app/network filters (with selected-first sorting and selected-only filter), validated configuration profiles, core maintenance and rollback, and backups. Magisk users can use the configuration file, command line and module action button.

Mihomo accepts native YAML/JSON configurations or node feeds containing a `proxies` array; sing-box accepts complete native JSON configurations. Other cores do not expose subscription updates. The bundled Android backend needs Android 8 or later and includes a YAML parser for Mihomo.

For pure Mihomo TUN, select **Mihomo / Clash → TUN** and restart the service. Edit `clash/config.yaml` (or your configured source file), not `clash/.box-runtime.yaml`. Box generates and validates the latter for both startup and hot reload. With the default empty blacklist, your own TUN filters are preserved.

If traffic stops when you leave the manager, run `su -c '/data/adb/box/scripts/box.iptables check'` while it is in the background. This checks the core's freezer group, live interface, route and forwarding rules. If an older process is still in the manager's app group, restart the service after upgrading. Reloading a subscription does not move the running process.

If this check returns `BOX_XTABLES_BUSY` (exit 75), the firewall lock prevented verification. Leave the proxy running and check again after the next health poll. In `tun` / `mixed` modes, if Android resets `ip_forward` to `0` after network or tethering changes, the daemon, `net.inotify`, and `ctwap-dns.sh` automatically restore forwarding via `box.iptables repair-forwarding` so TUN checks and `ctwap` DNS recovery are not blocked.

The update scheduler is separate from the proxy. To switch to a downloaded subscription, use its cached configuration, then apply it from Overview. No new download is required. A successful update removes superseded cache files once no running, pending or saved configuration uses them. Identical downloads reuse the same file. Box does not keep automatic configuration history; export a backup or save a profile if you want to keep a version.

Full configuration files and backups use chunked local requests to avoid shell argument-size limits. The WebUI keeps technical logs under **Settings → Logs & Diagnostics**. Review diagnostic exports before sharing; they can include device and network information. Backups explicitly contain subscription URLs. Old cron subscription settings migrate to the new scheduler without enabling previously disabled plans.

Updates preserve startup preferences even when other settings are not restored. Old `/data/adb/box/manual` files are migrated to disabled startup and manager-start linkage. For script-only updates, the old file supplies defaults for missing keys; explicit new keys take precedence.

### Maintenance commands
Run `box.tool help` to see all available commands:
```bash
su -c /data/adb/box/scripts/box.tool help
```

Commands include `check`, `geosub`, `geox`, `subs`, `upkernel`, `upxui`, `upyq`, `upcurl`, `reload`, `webroot`, `memcg`, `cpuset`, `blkio`, `bond0`, `bond1`, and `all`. The `subs` command documents subscription updates for `clash` only. Service commands are `start`, `stop`, `restart`, `status`, `cron`, and `kcron`; firewall commands are `enable`, `disable`, `renew`, `check`, and `repair-forwarding`.

Logs are stored in `/data/adb/box/run`. For more detailed configuration guidance, see the [English guide](docs/index_en.md), [Indonesian guide](docs/index_id.md), and [Chinese guide](docs/index_zh.md).

## Uninstall
Uninstall the module from the Magisk, KernelSU, or APatch manager. The uninstall script removes `/data/adb/box` and its service startup script. If data or service files remain, remove them manually:
```bash
su -c rm -rf /data/adb/box
su -c rm -rf /data/adb/service.d/box_service.sh
su -c rm -rf /data/adb/ksu/service.d/box_service.sh
su -c rm -rf /data/adb/modules/box_for_root
```

## Credits
- [CHIZI-0618/box4magisk](https://github.com/CHIZI-0618/box4magisk) for the original Box for Magisk module.

## License
This project is licensed under the GPL-3.0 license - see the [LICENSE](https://github.com/taamarin/box_for_magisk/blob/master/LICENSE) file for details.
