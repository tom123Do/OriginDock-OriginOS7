# Builds OriginDock with a plain Android SDK + JDK, no Gradle.
#
#   pwsh -File build.ps1            # compile, run RulesTest, assemble and sign
#   pwsh -File build.ps1 -NoSign    # assemble only (unsigned)
#
# Environment overrides:
#   ORIGIN_SDK            Android SDK root (default: ANDROID_HOME, then %LOCALAPPDATA%\Android\Sdk)
#   ORIGIN_PLATFORM       platform dir (default: newest under <sdk>\platforms)
#   ORIGIN_BUILD_TOOLS    build-tools dir (default: newest under <sdk>\build-tools with aapt2.exe)
#   ORIGIN_KEYSTORE       signing keystore (default: %USERPROFILE%\.origindock\development.p12)
#   ORIGIN_KEYSTORE_PASS  store/key password (default: android)
#   JAVA_HOME             JDK 17+ (default: java on PATH)

param(
    [switch]$NoSign
)

$ErrorActionPreference = 'Stop'

$root = Split-Path -Parent $MyInvocation.MyCommand.Path
$app = Join-Path $root 'app\src\main'
$src = Join-Path $app 'java\io\github\tom123do\origindock'
$version = (Select-String -Path (Join-Path $src 'Contract.java') -Pattern 'VERSION\s*=\s*"([^"]+)"' |
        Select-Object -First 1).Matches[0].Groups[1].Value
if (-not $version) { throw 'Could not read Contract.VERSION' }

function Find-Sdk {
    $candidates = @($env:ORIGIN_SDK, $env:ANDROID_HOME, $env:ANDROID_SDK_ROOT,
        (Join-Path $env:LOCALAPPDATA 'Android\Sdk'))
    foreach ($c in $candidates) {
        if ($c -and (Test-Path (Join-Path $c 'platforms'))) { return $c }
    }
    throw 'Android SDK not found. Set ORIGIN_SDK (or ANDROID_HOME).'
}

$sdk = Find-Sdk

if ($env:ORIGIN_PLATFORM) {
    $platformDir = $env:ORIGIN_PLATFORM
} else {
    $platformDir = Get-ChildItem (Join-Path $sdk 'platforms') -Directory |
            Where-Object { Test-Path (Join-Path $_.FullName 'android.jar') } |
            Sort-Object Name | Select-Object -Last 1 -ExpandProperty FullName
}
$androidJar = Join-Path $platformDir 'android.jar'
if (-not (Test-Path $androidJar)) { throw "android.jar not found: $androidJar" }

if ($env:ORIGIN_BUILD_TOOLS) {
    $bt = $env:ORIGIN_BUILD_TOOLS
} else {
    $bt = Get-ChildItem (Join-Path $sdk 'build-tools') -Directory |
            Where-Object { Test-Path (Join-Path $_.FullName 'aapt2.exe') } |
            Sort-Object Name | Select-Object -Last 1 -ExpandProperty FullName
}
if (-not $bt) { throw 'build-tools with aapt2.exe not found under the SDK' }

function Find-Tool([string]$name) {
    if ($env:JAVA_HOME) {
        $p = Join-Path $env:JAVA_HOME "bin\$name.exe"
        if (Test-Path $p) { return $p }
    }
    $cmd = Get-Command $name -ErrorAction SilentlyContinue
    if (-not $cmd) { throw "$name not found; install a JDK 17+ and set JAVA_HOME" }
    return $cmd.Source
}

$javac = Find-Tool 'javac'
$java = Find-Tool 'java'
$jar = Find-Tool 'jar'
$keytool = Find-Tool 'keytool'
if (-not $env:JAVA_HOME) { $env:JAVA_HOME = Split-Path (Split-Path $java) }

$work = Join-Path $root '.build\work'
$deps = Join-Path $root '.build\deps'
$dist = Join-Path $root 'dist'
if (Test-Path $work) { Remove-Item $work -Recurse -Force }
New-Item -ItemType Directory -Force -Path $work, $deps, $dist | Out-Null

# ---------------------------------------------------------------- Xposed API 82
$api = Join-Path $deps 'api-82.jar'
$apiSha = 'f48c635f1c7469fdec0e00ad2ea0b7a6b2f5b55065784a35b7ca3a84615e8e25'
if (-not (Test-Path $api)) {
    Write-Host 'Downloading Xposed API 82...'
    try {
        Invoke-WebRequest -Uri 'https://api.xposed.info/de/robv/android/xposed/api/82/api-82.jar' -OutFile $api
    } catch {
        & curl.exe -fsSL 'https://api.xposed.info/de/robv/android/xposed/api/82/api-82.jar' -o $api
        if ($LASTEXITCODE -ne 0) { throw 'Could not download Xposed API 82; place it at .build\deps\api-82.jar' }
    }
}
$actualSha = (Get-FileHash $api -Algorithm SHA256).Hash.ToLowerInvariant()
if ($actualSha -ne $apiSha) { throw "Unexpected hash for Xposed API jar: $actualSha" }

Write-Host "OriginDock $version | $bt | $platformDir"

# ---------------------------------------------------------------- rules tests
$testDir = Join-Path $work 'test'
New-Item -ItemType Directory -Force -Path $testDir | Out-Null
& $javac --release 17 -proc:none -encoding UTF-8 -d $testDir `
    (Join-Path $src 'Contract.java') (Join-Path $src 'Rules.java') (Join-Path $root 'tests\RulesTest.java')
if ($LASTEXITCODE -ne 0) { throw 'javac failed for the rules test' }
& $java -cp $testDir io.github.tom123do.origindock.RulesTest
if ($LASTEXITCODE -ne 0) { throw 'RulesTest failed' }

# ---------------------------------------------------------------- resources
$resZip = Join-Path $work 'res.zip'
& "$bt\aapt2.exe" compile --dir (Join-Path $app 'res') -o $resZip
if ($LASTEXITCODE -ne 0) { throw 'aapt2 compile failed' }

$gen = Join-Path $work 'gen'
New-Item -ItemType Directory -Force -Path $gen | Out-Null
$moduleApk = Join-Path $work 'module.apk'
& "$bt\aapt2.exe" link -o $moduleApk -I $androidJar --manifest (Join-Path $app 'AndroidManifest.xml') `
    -A (Join-Path $app 'assets') --java $gen $resZip
if ($LASTEXITCODE -ne 0) { throw 'aapt2 link failed' }

# ---------------------------------------------------------------- compile
$classes = Join-Path $work 'classes'
New-Item -ItemType Directory -Force -Path $classes | Out-Null
$sourceList = Join-Path $work 'sources.txt'
$sources = @()
$sources += Get-ChildItem (Join-Path $app 'java') -Recurse -Filter '*.java' | ForEach-Object FullName
$sources += Get-ChildItem $gen -Recurse -Filter '*.java' | ForEach-Object FullName
# Write the javac argfile as UTF-8 WITHOUT a BOM (Windows PowerShell 5's `-Encoding utf8`
# adds one, which makes javac reject the file; .NET's UTF8Encoding(false) works in PS 5 and 7).
$sourceLines = @($sources | ForEach-Object { '"' + ($_ -replace '\\', '/') + '"' })
[System.IO.File]::WriteAllLines($sourceList, [string[]]$sourceLines, (New-Object System.Text.UTF8Encoding($false)))
& $javac --release 17 -proc:none -encoding UTF-8 -Xlint:-options `
    -classpath "$androidJar;$api" -d $classes "@$sourceList"
if ($LASTEXITCODE -ne 0) { throw 'javac failed' }

$moduleJar = Join-Path $work 'module.jar'
& $jar --create --file $moduleJar -C $classes .
if ($LASTEXITCODE -ne 0) { throw 'jar failed' }

# ---------------------------------------------------------------- dex
$dexDir = Join-Path $work 'dex'
New-Item -ItemType Directory -Force -Path $dexDir | Out-Null
& $java -cp (Join-Path $bt 'lib\d8.jar') com.android.tools.r8.D8 --release --min-api 33 `
    --lib $androidJar --classpath $api --output $dexDir $moduleJar
if ($LASTEXITCODE -ne 0) { throw 'd8 failed' }

$dex = Join-Path $dexDir 'classes.dex'
if (-not (Test-Path $dex)) { throw 'd8 produced no classes.dex' }

$dumpPath = Join-Path $work 'dexdump.txt'
& "$bt\dexdump.exe" $dex | Out-File -FilePath $dumpPath -Encoding utf8
if ($LASTEXITCODE -ne 0) { throw 'dexdump failed' }
$dump = Get-Content $dumpPath -Raw
$defs = [regex]::Matches($dump, "Class descriptor  : '([^']+)'") | ForEach-Object { $_.Groups[1].Value }
$entry = (Get-Content (Join-Path $app 'assets\xposed_init') -Raw).Trim().Replace('.', '/')
if ($defs -notcontains "L$entry;") { throw "xposed_init entry L$entry; is not in the dex" }
if ($defs | Where-Object { $_ -like 'Lde/robv/android/xposed/*' }) {
    throw 'Xposed API classes must not be bundled into the module dex'
}
$appDefs = $defs | Where-Object { $_ -like 'Lio/github/origindock/*' }
Write-Host ("Dex classes: " + $appDefs.Count + " module, " + $defs.Count + " total")

& $jar --update --file $moduleApk --no-compress -C $dexDir classes.dex
if ($LASTEXITCODE -ne 0) { throw 'jar update failed' }

# ---------------------------------------------------------------- align + sign
$aligned = Join-Path $work 'aligned.apk'
& "$bt\zipalign.exe" -f 4 $moduleApk $aligned
if ($LASTEXITCODE -ne 0) { throw 'zipalign failed' }

$out = Join-Path $dist 'OriginDock.apk'
if ($NoSign) {
    Copy-Item $aligned $out -Force
} else {
    $ks = if ($env:ORIGIN_KEYSTORE) { $env:ORIGIN_KEYSTORE } else { Join-Path $env:USERPROFILE '.origindock\development.p12' }
    $pass = if ($env:ORIGIN_KEYSTORE_PASS) { $env:ORIGIN_KEYSTORE_PASS } else { 'android' }
    if (-not (Test-Path $ks)) {
        Write-Host "Creating development keystore $ks"
        New-Item -ItemType Directory -Force -Path (Split-Path $ks) | Out-Null
        & $keytool -genkeypair -storetype PKCS12 -keystore $ks -storepass $pass -keypass $pass `
            -alias origindock-dev -keyalg RSA -keysize 3072 -validity 10000 `
            -dname 'CN=OriginDock Local Development'
        if ($LASTEXITCODE -ne 0) { throw 'keytool failed' }
    }
    $signed = Join-Path $work 'signed.apk'
    & "$bt\apksigner.bat" sign --ks $ks --ks-key-alias origindock-dev `
        --ks-pass "pass:$pass" --key-pass "pass:$pass" --v4-signing-enabled false `
        --out $signed $aligned
    if ($LASTEXITCODE -ne 0) { throw 'apksigner sign failed' }
    & "$bt\apksigner.bat" verify $signed
    if ($LASTEXITCODE -ne 0) { throw 'apksigner verify failed' }
    & "$bt\zipalign.exe" -c 4 $signed
    if ($LASTEXITCODE -ne 0) { throw 'zipalign check failed' }
    Copy-Item $signed $out -Force
}

& "$bt\aapt2.exe" dump badging $out | Select-Object -First 3
$hash = (Get-FileHash $out -Algorithm SHA256).Hash
$size = (Get-Item $out).Length
Write-Host "Built $out ($size bytes)"
Write-Host "SHA256 $hash"
