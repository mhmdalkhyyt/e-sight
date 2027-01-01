# E-sight PC runner launcher for Windows: puts video clips through the phone app's decision code
# (kotlin/core) and the same YOLO11n model, and prints numbers per clip and in total. No window;
# the phone app is the visual simulator.
#
#   .\dev\clips.cmd dev\videos\JAAD_clips                     # a whole folder
#   .\dev\clips.cmd dev\videos\JAAD_clips\video_0001.mp4      # one clip (or several)
#   .\dev\clips.cmd dev\videos\JAAD_clips --set detect.conf=0.4
#   .\dev\clips.cmd --replay phone-test\logs\trace_*.jsonl    # re-run a phone trace with new settings
#   .\dev\clips.cmd video_0001.mp4 --with-pi                  # also light the Pi program (simulated strip)
#
# First run: downloads a Java runtime if none is installed (into %LOCALAPPDATA%\e-sight), the ONNX
# models from the phone-probe-latest GitHub release (using this PC's GitHub sign-in), and builds
# the runner with Gradle (a few minutes). Results go to code\dev\out\ (CSV + trace).
$ErrorActionPreference = "Stop"
[Net.ServicePointManager]::SecurityProtocol = [Net.SecurityProtocolType]::Tls12  # Windows PowerShell 5.1 default is older
$code = Split-Path -Parent $PSScriptRoot
$repo = Split-Path -Parent $code
$kotlin = Join-Path $repo "kotlin"
$models = Join-Path $kotlin "models"
$outDir = Join-Path $PSScriptRoot "out"
$Repo = "mhmdalkhyyt/e-sight"

# --- Java 17..23 JDK (Gradle 8.11 needs a JDK with javac, up to Java 23) --------------------
function Get-JavaMajor($javaExe) {
    $prev = $ErrorActionPreference
    try {
        $ErrorActionPreference = "Continue"
        $v = & $javaExe -version 2>&1 | Select-Object -First 1
        if ("$v" -match '"(\d+)') { return [int]$Matches[1] }
    } catch {} finally {
        $ErrorActionPreference = $prev
    }
    return 0
}
function Test-JdkHome($dir) {
    if (-not $dir) { return $false }
    $javaExe = Join-Path $dir "bin\java.exe"
    $javacExe = Join-Path $dir "bin\javac.exe"
    if (-not ((Test-Path $javaExe) -and (Test-Path $javacExe))) { return $false }
    $major = Get-JavaMajor $javaExe
    return ($major -ge 17 -and $major -le 23)
}
$javaHome = $null
if (Test-JdkHome $env:JAVA_HOME) {
    $javaHome = $env:JAVA_HOME
} elseif (Get-Command java -ErrorAction SilentlyContinue) {
    $candidate = Split-Path -Parent (Split-Path -Parent (Get-Command java).Source)
    if (Test-JdkHome $candidate) { $javaHome = $candidate }
}
if (-not $javaHome) {
    $jdkRoot = Join-Path $env:LOCALAPPDATA "e-sight\jdk"
    $found = Get-ChildItem $jdkRoot -Directory -ErrorAction SilentlyContinue | Where-Object { Test-JdkHome $_.FullName } | Select-Object -First 1
    if (-not $found) {
        Write-Host "No JDK 17-23 found. Downloading a Java 21 JDK (Eclipse Temurin, ~190 MB) into $jdkRoot ..."
        New-Item -ItemType Directory -Force $jdkRoot | Out-Null
        $zip = Join-Path $jdkRoot "jdk.zip"
        $ProgressPreference = "SilentlyContinue"
        Invoke-WebRequest -UseBasicParsing -Uri "https://api.adoptium.net/v3/binary/latest/21/ga/windows/x64/jdk/hotspot/normal/eclipse" -OutFile $zip
        Expand-Archive -Force $zip $jdkRoot
        Remove-Item $zip
        $found = Get-ChildItem $jdkRoot -Directory | Where-Object { Test-JdkHome $_.FullName } | Select-Object -First 1
        if (-not $found) { throw "Java download did not unpack as expected in $jdkRoot" }
    }
    $javaHome = $found.FullName
}
$env:JAVA_HOME = $javaHome

# --- Models (ONNX copies of the phone's YOLO11n, same weights) ----------------------------
function Get-GitHubToken {
    $gh = Get-Command gh -ErrorAction SilentlyContinue
    if ($gh) {
        $t = (& gh auth token 2>$null)
        if ($LASTEXITCODE -eq 0 -and $t) { return $t.Trim() }
    }
    if (Get-Command git -ErrorAction SilentlyContinue) {
        # Ask Git's credential manager for the github.com login it already has (never prompts here).
        $env:GCM_INTERACTIVE = "never"; $env:GIT_TERMINAL_PROMPT = "0"
        $out = "protocol=https`nhost=github.com`n`n" | & git credential fill 2>$null
        foreach ($line in $out) { if ($line -like "password=*") { return $line.Substring(9) } }
    }
    return $null
}
$needed = @("yolo11n_640.onnx", "yolo11n_320.onnx") | Where-Object { -not (Test-Path (Join-Path $models $_)) }
if ($needed -and -not ($args -contains "--replay")) {
    New-Item -ItemType Directory -Force $models | Out-Null
    $token = Get-GitHubToken
    if ($token) {
        try {
            $h = @{ Authorization = "Bearer $token"; "X-GitHub-Api-Version" = "2022-11-28"; "User-Agent" = "esight-clips" }
            $rel = Invoke-RestMethod -Headers $h -Uri "https://api.github.com/repos/$Repo/releases/tags/phone-probe-latest"
            $h2 = $h.Clone(); $h2["Accept"] = "application/octet-stream"
            $ProgressPreference = "SilentlyContinue"
            foreach ($name in $needed) {
                $asset = $rel.assets | Where-Object { $_.name -eq $name } | Select-Object -First 1
                if ($asset) {
                    Write-Host "Downloading $name from the phone-probe-latest release ..."
                    Invoke-WebRequest -UseBasicParsing -Headers $h2 -Uri $asset.url -OutFile (Join-Path $models "$name.part")
                    Move-Item -Force (Join-Path $models "$name.part") (Join-Path $models $name)
                }
            }
        } catch { Write-Host "Model download failed ($($_.Exception.Message))." }
    } else { Write-Host "No GitHub sign-in found on this PC (gh or Git), so the models can't be downloaded." }
    if (-not (Test-Path (Join-Path $models "yolo11n_640.onnx"))) {
        $py = Join-Path $code ".venv-dev\Scripts\python.exe"
        if (-not (Test-Path $py)) { throw "No model found in $models. Sign in to GitHub (gh auth login or Git credential manager) so clips.cmd can download them from phone-probe-latest, or export them with kotlin\tools\export_onnx.py." }
        Write-Host "Exporting the models with code\.venv-dev (Ultralytics) ..."
        & $py -m pip install --quiet "onnx>=1.17"
        & $py (Join-Path $kotlin "tools\export_onnx.py") $models
        if ($LASTEXITCODE -ne 0) { throw "Model export failed" }
    }
}

# --- Optional: the Pi's own LED program with a simulated strip ----------------------------
$rest = New-Object System.Collections.Generic.List[string]
$withPi = $false
foreach ($a in $args) { if ($a -eq "--with-pi") { $withPi = $true } else { $rest.Add([string]$a) } }
if ($withPi) {
    $py = @(
        (Join-Path $code "venv\Scripts\python.exe"),
        (Join-Path $code ".venv-dev\Scripts\python.exe")
    ) | Where-Object { Test-Path $_ } | Select-Object -First 1
    if (-not $py) {
        $cmd = Get-Command python -ErrorAction SilentlyContinue
        if ($cmd) { $py = $cmd.Source }
    }
    if (-not $py) { throw "--with-pi needs Python with PyYAML (pip install -r code\requirements.txt)." }
    Write-Host "Starting the LED node (led_node.py --test) in its own window ..."
    Start-Process -FilePath $py -ArgumentList "led_node.py", "--test" -WorkingDirectory $code
    Start-Sleep -Seconds 2
    $rest.Add("--send"); $rest.Add("127.0.0.1"); $rest.Add("--realtime")
}

# --- Build (incremental) and run -----------------------------------------------------------
Write-Host "Building the PC runner (first time takes a few minutes) ..."
& (Join-Path $kotlin "gradlew.bat") -p $kotlin --quiet :sim:installDist
if ($LASTEXITCODE -ne 0) { throw "Build failed; see the errors above" }

New-Item -ItemType Directory -Force $outDir | Out-Null
$stamp = (Get-Date).ToString("yyyyMMdd-HHmmss")
if (-not ($rest -contains "--csv")) { $rest.Add("--csv"); $rest.Add((Join-Path $outDir "clips-$stamp.csv")) }
if (-not ($rest -contains "--trace")) { $rest.Add("--trace"); $rest.Add((Join-Path $outDir "trace-$stamp.jsonl")) }
& (Join-Path $kotlin "sim\build\install\esight-sim\bin\esight-sim.bat") --models $models @rest
exit $LASTEXITCODE
