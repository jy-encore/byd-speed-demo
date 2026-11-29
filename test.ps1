param([string]$JdkPath = 'C:\Program Files\Java\jdk-21.0.10')
$ErrorActionPreference = 'Stop'
$root = $PSScriptRoot
$out = Join-Path $root 'work\tests'
New-Item -ItemType Directory -Force -Path $out | Out-Null
$src = Join-Path $root 'app\src\main\java\dev\encore\bydspeed'
& (Join-Path $JdkPath 'bin\javac.exe') -encoding UTF-8 --release 8 -d $out (Join-Path $src 'AdbClient.java') (Join-Path $src 'SpeedCodec.java') (Join-Path $root 'tests\ProtocolTest.java')
if ($LASTEXITCODE -ne 0) { throw 'Test compilation failed' }
& (Join-Path $JdkPath 'bin\java.exe') -cp $out dev.encore.bydspeed.ProtocolTest
if ($LASTEXITCODE -ne 0) { throw 'Protocol tests failed' }
