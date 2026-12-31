# Box manager backend

Box starts a persistent backend at boot, independently of proxy autostart.
Closing the WebUI leaves the backend, any running core, and scheduled tasks
under Box control. Stopping the proxy does not stop the backend.

```sh
su -c '/data/adb/box/scripts/box.api status'
su -c '/data/adb/box/scripts/box.api daemon-start'
su -c '/data/adb/box/scripts/box.api diagnostics'
```

`daemon-start` returns after the backend responds and can be repeated.
`status` and `diagnostics` report `daemon_running`, `daemon_pid`,
`daemon_health`, and `daemon_checked_at` (Unix milliseconds) separately from
the core's `running` and `healthy`. They do not launch either process. A
stopped proxy is a normal monitored state. The backend checks active network
rules roughly every 30 seconds and records status under `run/daemon/`.
It reports faults without automatically restarting the proxy.

If a read-only rule check cannot acquire the xtables lock after bounded
retries, `box.iptables check` returns 75 with `BOX_XTABLES_BUSY:`. The daemon
reports `daemon_health: "busy"` and `check_busy: true`. In this state
`healthy: false` means verification is outstanding, not that rules are absent.
Do not restart a running core solely because of a busy result.

`box/scripts/box.api <operation> <base64-json>` returns
`{"ok":true,"data":...}` or `{"ok":false,"error":{"code":...,"message":...}}`.
The WebUI shares this API with CLI callers. `BoxDaemon.java` handles requests
serially over an Android abstract Unix socket. Both peers require UID 0.
Each connection carries one request and one reply, each prefixed by a
four-byte big-endian length. Requests are limited to 128 KiB and replies to
32 MiB; large edits use the existing chunked upload operations. If the client
disconnects, Box finishes an accepted command without replaying it. Refresh
status or check the task list before retrying.

Long updates return a `job_id`. Downloads run in separate workers; automatic
application of a subscription goes back through the daemon's command loop.
The scheduler runs in that same loop. `daemon-stop` stops admissions and
drains workers without stopping the proxy. The installer's `quiesce` also
keeps commands suspended until `resume`. While offline, the manager can still
read local status, edit settings, and stop the proxy. A start request may
restore the backend if the module is enabled and not upgrading.

JSON metadata is stored under `/data/adb/box`. Subscription caches are immutable
versions; a candidate configuration references verified files and is validated
before it can replace the active configuration. Hot application is supported
for Mihomo through its authenticated loopback API. sing-box candidates require
an explicit restart or the next manual start. Other cores expose local
configuration/maintenance features only; Hysteria offline validation is not
claimed.

The scheduler uses the phone's timezone and cron expressions.
It can update subscriptions while the proxy is stopped. It never
starts the proxy. A scheduled failure retries at most twice. Android sleep or
network availability can delay execution.

For Mihomo, `clash/config.yaml` (or `name_clash_config`) is the editable source.
Startup, config checks and hot reload render it with the same YAML parser,
network preferences and app filters. A plain start leaves the source intact.
`box.iptables enable` confirms the new runtime after installation and checks.
When installation succeeds but a read is busy, Box keeps the rules and
rechecks them on the next health poll. Use `sbfr start` to run both steps.
A failed start restores the previous runtime.
Use `box.iptables check` to inspect the applied state without changing it.

Build from PowerShell with JDK and Android SDK 36 (build-tools 36.1.0) installed.
The build downloads SnakeYAML Engine 2.10 from Maven Central on first use.
The DEX bundles the parser; its license is in `box/tools/snakeyaml-LICENSE.txt`.

```powershell
./tools/box-manager/build.ps1
```

Run the host-side renderer regression test after building:

```powershell
$sdk = if ($env:ANDROID_HOME) { $env:ANDROID_HOME } else { "$env:LOCALAPPDATA/Android/Sdk" }
$dir = 'work/box-manager-build'
$cp = "$dir;$dir/snakeyaml-engine-2.10.jar;$sdk/platforms/android-36/android.jar"
javac --release 8 -encoding UTF-8 -classpath $cp -d $dir tools/box-manager/MihomoTest.java
$env:BOX_ROOT = Join-Path $dir ("render-" + [guid]::NewGuid())
java -classpath $cp MihomoTest
```

For the host protocol test add an `org.json` JAR (tested with 20240303)
before `android.jar`. The test uses byte streams, not Android socket APIs.

```powershell
$json = Get-ChildItem "$env:USERPROFILE/.gradle/caches/modules-2/files-2.1/org.json/json" -Filter '*.jar' -Recurse | Select-Object -First 1 -ExpandProperty FullName
$cp = "$dir;$dir/snakeyaml-engine-2.10.jar;$json;$sdk/platforms/android-36/android.jar"
javac --release 8 -encoding UTF-8 -classpath $cp -d $dir tools/box-manager/DaemonTest.java
$env:BOX_ROOT = Join-Path $dir ("daemon-" + [guid]::NewGuid())
$env:BOX_MODULE = Join-Path $env:BOX_ROOT 'module'
java -classpath $cp DaemonTest
```

