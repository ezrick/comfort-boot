$ErrorActionPreference = 'Stop'
$jdk = Get-ChildItem 'D:\rick\tools\jdk-17*' -Directory | Select-Object -First 1
if (!$jdk) { throw 'JDK 17 not found' }
$hmi = Join-Path $PSScriptRoot '..\ivi-analysis\hmi.jar'
if ((Get-FileHash $hmi).Hash -ne 'C27E37F93B9877C023487AF8566E5CB33B9475835FCEE6FE1B68F6C8AFFC7E17') {
    throw 'Expected SW 2995 HMI'
}
$out = Join-Path $PSScriptRoot 'out'
$null = New-Item -ItemType Directory -Force -Path "$out\classes","$out\tests"
& "$jdk\bin\javac.exe" -encoding UTF-8 -source 8 -target 8 -Xlint:-options -cp $hmi -d "$out\classes" "$PSScriptRoot\src\Start.java" "$PSScriptRoot\src\Comfort.java"
if ($LASTEXITCODE) { throw 'Build failed' }
& "$jdk\bin\javac.exe" --release 8 -encoding UTF-8 -cp "$hmi;$out\classes" -d "$out\tests" "$PSScriptRoot\test\ComfortTest.java"
if ($LASTEXITCODE) { throw 'Test build failed' }
$samples = Join-Path $PSScriptRoot '..\vehicle-data-probe\results\viwi\live-20261215\visible-pages.log'
& "$jdk\bin\java.exe" -cp "$out\tests;$out\classes;$hmi" vw.comfort.ComfortTest $samples
if ($LASTEXITCODE) { throw 'Test failed' }
Set-Content -Encoding ascii -LiteralPath "$out\manifest.mf" -Value "Agent-Class: vw.comfort.Comfort"
& "$jdk\bin\jar.exe" cfm "$out\comfort.jar" "$out\manifest.mf" -C "$out\classes" vw
if ($LASTEXITCODE) { throw 'Packaging failed' }
