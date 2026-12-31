# ctwap DNS repair (Android 16)

This helper was verified on the connected OnePlus PKG110. It uses private
Android APIs and is not a portable Android DNS configuration tool.

The module includes `box/scripts/ctwap-dns.sh` and
`box/tools/ctwap-dns.dex`. The existing installer moves the complete `box/`
tree into `/data/adb/box/`, including both files, on fresh installs and updates.
The Java source is included here. No compilation is needed on the phone.

To rebuild the bundled DEX from PowerShell with JDK and Android SDK installed:

```powershell
$buildDir = Join-Path $env:TEMP 'ctwap-dns-build'
New-Item -ItemType Directory -Force $buildDir | Out-Null
javac --release 8 -d $buildDir tools/ctwap-dns/CtwapDns.java
# Adjust the Android SDK build-tools version to match your installation.
& "$env:LOCALAPPDATA/Android/Sdk/build-tools/36.1.0/d8.bat" --min-api 26 --output $buildDir (Join-Path $buildDir 'CtwapDns.class')
Copy-Item (Join-Path $buildDir 'classes.dex') box/tools/ctwap-dns.dex
```

The shell script automatically applies only when the **active default network** has APN
`ctwap`, has no system DNS, private DNS is OFF, and Box is running Clash in
pure TUN mode with a healthy interface and forwarding rules. The interface
comes from the applied network state (default `meta`), not the saved settings.
The WebUI shows the live Android resolver addresses separately from the
saved IPv4 addresses in `ctwap-dns.conf` (defaults: `223.5.5.5` and
`119.29.29.29`). From the same page an explicit apply may replace addresses
even when unchanged. Unmarked addresses require an explicit replacement
request matching the displayed resolver list. Both operations require
no carrier-supplied DNS. It verifies the new addresses by reading them back.
DNS settings apply through `IDnsResolver.setResolverConfiguration`; they do
not modify APN data, Android LinkProperties or Mihomo's upstream DNS.

Run as root:

```sh
sh /data/adb/box/scripts/ctwap-dns.sh --check  # inspect without changes
sh /data/adb/box/scripts/ctwap-dns.sh          # apply if eligible
```

`box.iptables` invokes the helper after a successful `enable` or `renew`.
`net.inotify` also rechecks two seconds after the last observed network
file event in `/data/misc/net`, even when Wi-Fi service control is off.
The daemon also checks about every 30 seconds while Clash TUN is healthy,
so a missing resolver can be repaired without a network event. See `/data/adb/box/run/ctwap-dns.log`
for the result. Reconnecting the mobile network can clear a previous injection.
