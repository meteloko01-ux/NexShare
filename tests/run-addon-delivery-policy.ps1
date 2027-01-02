$ErrorActionPreference = 'Stop'
$Repo = Split-Path -Parent $PSScriptRoot
$JdkRoot = Join-Path $Repo '.tools/jdk'
$Jdk = Get-ChildItem $JdkRoot -Directory | Select-Object -First 1
if (-not $Jdk) { throw "JDK not found under $JdkRoot" }
$Javac = Join-Path $Jdk.FullName 'bin/javac.exe'
$Java = Join-Path $Jdk.FullName 'bin/java.exe'
if (-not (Test-Path $Javac) -or -not (Test-Path $Java)) { throw "JDK compiler/runtime missing under $($Jdk.FullName)" }
$Out = Join-Path $env:RUNNER_TEMP 'nexshare-addon-delivery-policy-test'
New-Item -ItemType Directory -Force -Path $Out | Out-Null
$Policy = Join-Path $Repo 'app/src/com/nexshare/AddonDeliveryPolicy.java'
$HlsPolicy = Join-Path $Repo 'app/src/com/nexshare/HlsPlaylistDurationPolicy.java'
$BackpressurePolicy = Join-Path $Repo 'app/src/com/nexshare/HlsBackpressurePolicy.java'
$TorrentWindowPolicy = Join-Path $Repo 'app/src/com/nexshare/TorrentPieceWindowPolicy.java'
$StreamingDeadlinePolicy = Join-Path $Repo 'app/src/com/nexshare/TorrentStreamingDeadlinePolicy.java'
$Test = Join-Path $PSScriptRoot 'java/com/nexshare/AddonDeliveryPolicyTest.java'
& $Javac -encoding UTF-8 -Xlint:all -Werror -d $Out $Policy $HlsPolicy $BackpressurePolicy $TorrentWindowPolicy $StreamingDeadlinePolicy $Test
if ($LASTEXITCODE -ne 0) { throw 'Addon delivery policy test compilation failed.' }
& $Java -cp $Out com.nexshare.AddonDeliveryPolicyTest
if ($LASTEXITCODE -ne 0) { throw 'Addon delivery policy tests failed.' }
