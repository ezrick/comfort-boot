param(
    [Parameter(Position=0)]
    [ValidateSet('enable','disable','status','check','prepare')]
    [string]$Action = 'status'
)
$ErrorActionPreference = 'Stop'
$prepare = $Action -eq 'prepare'
if ($prepare) { $Action = 'enable' }
$connection = @('-o','BatchMode=yes','-o','StrictHostKeyChecking=yes','-o','ConnectTimeout=5',
    '-o','ServerAliveInterval=5','-o','ServerAliveCountMax=2',
    '-i',(Join-Path $HOME '.ssh/id_ed25519'),'root@10.173.189.1')
$script = @'
set -eu
umask 077
base=/lge/app_rw/vw-comfort-boot
test ! -L "$base"
'@
$check = @'
test "$(id -u)" = 0
test -x /lge/hmi/jvm/bin/java
test -f /lge/hmi/jvm/lib/tools.jar
test -x /usr/bin/LayerManagerControl
test -n "$(cat /proc/sys/kernel/random/boot_id)"
hmi=/vw/hmi/jar/MIBHMI-STD-HCN1.1.134-bin.jar
test "$(sha256sum "$hmi" | cut -d' ' -f1)" = c27e37f93b9877c023487af8566e5cb33b9475835fcee6fe1b68f6c8affc7e17
hook=/data/lge/wlan/hook.sh
test -f "$hook" && test ! -L "$hook" && test "$(stat -c %u "$hook")" = 0 || exit 2
/bin/sh -n "$hook"
if ! grep -Fqx '  /bin/sh /lge/app_rw/vw-comfort-boot/boot.sh boot >/dev/null 2>&1 &' "$hook"; then
    test "$(grep -Fxc '  /bin/sh /lge/app_rw/smartlight-agl/boot-start.sh >/dev/null 2>&1 &' "$hook")" = 1
fi
echo SW2995-boot-hook-ok
'@
if ($Action -in 'enable','check') {
    $script += "`n" + $check
}
if ($Action -eq 'enable') {
    if (Test-Path "$PSScriptRoot/build.ps1") { & "$PSScriptRoot/build.ps1" }
    $script += @'

if [ ! -d "$base" ]; then mkdir -m 700 "$base"; fi
test "$(stat -c %u:%a "$base")" = 0:700
cd "$base"
stage=$(mktemp -d "$base/.stage.XXXXXX")
trap 'rm -f "$stage/comfort.jar" "$stage/boot.sh" "$stage/package.sha256"; rmdir "$stage"' EXIT
cd "$stage"
'@
    foreach ($name in 'boot.sh','out/comfort.jar') {
        $path = Join-Path $PSScriptRoot $name
        $bytes = [IO.File]::ReadAllBytes($path)
        if ($name -eq 'boot.sh') {
            $bytes = [Text.Encoding]::UTF8.GetBytes([IO.File]::ReadAllText($path).Replace("`r",""))
        }
        $file = Split-Path $path -Leaf
        $encoded = [Convert]::ToBase64String($bytes)
        $sha = [Security.Cryptography.SHA256]::Create()
        try { $hash = [BitConverter]::ToString($sha.ComputeHash($bytes)).Replace('-','').ToLowerInvariant() }
        finally { $sha.Dispose() }
        $script += "`nprintf '%s' '$encoded' | base64 -d > $file`necho '$hash  $file' >> package.sha256"
    }
    $script += @'

sha256sum -c package.sha256
/bin/sh -n boot.sh
mv comfort.jar boot.sh package.sha256 "$base/"
cd "$base"
/bin/sh boot.sh enable
sha256sum -c package.sha256
/bin/sh -n "$hook"
test "$(grep -Fxc '  /bin/sh /lge/app_rw/vw-comfort-boot/boot.sh boot >/dev/null 2>&1 &' "$hook")" = 1
test "$(cat installed-this-boot)" = "$(cat /proc/sys/kernel/random/boot_id)"
/bin/sh boot.sh status
'@
} elseif ($Action -in 'status','disable') {
    $script += "`n" + 'if test -f "$base/boot.sh"; then /bin/sh "$base/boot.sh" ' + $Action + '; else echo not-installed; fi'
}
if ($prepare) {
    [IO.File]::WriteAllText("$PSScriptRoot/out/install.sh", ($script.Replace("`r","") + "`n"), [Text.Encoding]::ASCII)
    return
}
$script | ssh @connection "tr -d '\r' | /bin/sh -s"
if ($LASTEXITCODE) { throw "Comfort $Action failed (SSH exit $LASTEXITCODE)" }
