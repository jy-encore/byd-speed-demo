param(
    [string]$SdkPath = $env:ANDROID_HOME,
    [string]$JdkPath = $env:JAVA_HOME
)
$ErrorActionPreference = 'Stop'
Set-StrictMode -Version Latest
if (-not $SdkPath) { $SdkPath = 'E:\AndroidSDK' }
if (-not $JdkPath) { $JdkPath = 'C:\Program Files\Java\jdk-21.0.10' }
$root = $PSScriptRoot
$work = Join-Path $root 'work\build'
$output = Join-Path $root 'outputs'
$tools = Join-Path $SdkPath 'build-tools\36.0.0'
$android = Join-Path $SdkPath 'platforms\android-37.0\android.jar'
$java = Join-Path $JdkPath 'bin\java.exe'
$javac = Join-Path $JdkPath 'bin\javac.exe'
$jar = Join-Path $JdkPath 'bin\jar.exe'
$keytool = Join-Path $JdkPath 'bin\keytool.exe'
foreach ($required in @($java,$javac,$jar,$keytool,$android,(Join-Path $tools 'aapt2.exe'))) {
    if (-not (Test-Path -LiteralPath $required)) { throw "Missing build tool: $required" }
}
function Invoke-Checked {
    param([string]$Executable, [string[]]$Arguments)
    & $Executable @Arguments
    if ($LASTEXITCODE -ne 0) { throw "$Executable failed with exit code $LASTEXITCODE" }
}
New-Item -ItemType Directory -Force -Path $work,$output,(Join-Path $work 'classes'),(Join-Path $work 'dex') | Out-Null
$sources = @(Get-ChildItem -LiteralPath (Join-Path $root 'app\src\main\java') -Filter '*.java' -Recurse | ForEach-Object { $_.FullName })
Invoke-Checked $javac (@('-encoding','UTF-8','--release','8','-classpath',$android,'-d',(Join-Path $work 'classes')) + $sources)
Invoke-Checked $jar @('cf',(Join-Path $work 'classes.jar'),'-C',(Join-Path $work 'classes'),'.')
Invoke-Checked $java @('-cp',(Join-Path $tools 'lib\d8.jar'),'com.android.tools.r8.D8','--min-api','26','--lib',$android,'--output',(Join-Path $work 'dex'),(Join-Path $work 'classes.jar'))
Invoke-Checked (Join-Path $tools 'aapt2.exe') @('link','-o',(Join-Path $work 'unsigned.apk'),'--manifest',(Join-Path $root 'app\src\main\AndroidManifest.xml'),'-I',$android,'--min-sdk-version','26','--target-sdk-version','32')
Invoke-Checked $jar @('uf',(Join-Path $work 'unsigned.apk'),'-C',(Join-Path $work 'dex'),'classes.dex')
Invoke-Checked (Join-Path $tools 'zipalign.exe') @('-f','-p','4',(Join-Path $work 'unsigned.apk'),(Join-Path $work 'aligned.apk'))
$keystore = Join-Path $root 'work\demo-signing.jks'
if (-not (Test-Path -LiteralPath $keystore)) {
    Invoke-Checked $keytool @('-genkeypair','-keystore',$keystore,'-storepass','android','-keypass','android','-alias','demo','-keyalg','RSA','-keysize','2048','-validity','3650','-dname','CN=DiLink Speed Demo','-storetype','JKS')
}
$apk = Join-Path $output 'byd-speed-demo.apk'
Invoke-Checked $java @('-jar',(Join-Path $tools 'lib\apksigner.jar'),'sign','--ks',$keystore,'--ks-key-alias','demo','--ks-pass','pass:android','--key-pass','pass:android','--out',$apk,(Join-Path $work 'aligned.apk'))
Invoke-Checked $java @('-jar',(Join-Path $tools 'lib\apksigner.jar'),'verify','--verbose','--print-certs',$apk)
Invoke-Checked (Join-Path $tools 'zipalign.exe') @('-c','-p','4',$apk)
$hash = (Get-FileHash -LiteralPath $apk -Algorithm SHA256).Hash.ToLowerInvariant()
[IO.File]::WriteAllText((Join-Path $output 'byd-speed-demo.apk.sha256'), "$hash  byd-speed-demo.apk`n")
Write-Output "APK: $apk"
