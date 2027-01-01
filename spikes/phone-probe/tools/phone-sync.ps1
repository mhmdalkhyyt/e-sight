<#
  E-sight phone sync (Windows). Double-click phone-sync.cmd with the phone plugged in by USB.

  1. Puts the newest esight-probe*.apk from this folder on the phone:
     - with USB debugging on (adb from .\platform-tools or PATH): installs it directly;
     - otherwise copies it to the phone's Download folder; then on the phone open
       My Files > Downloads and tap the APK.
  2. Copies new log dumps from the phone's Download\E-sight folder to .\logs here.
  3. Copies new "Something's wrong here" reports (Download\E-sight\reports, one zip each) to
     .\reports here and unpacks each into its own folder.

  Phone: unlocked, USB mode "File transfer" (pull down the notification shade to change it).
  0. First fetches the newest build from the GitHub pre-release "phone-probe-latest" into this
     folder as esight-probe-gh-<build time>.apk, using the PC's existing GitHub sign-in (GitHub CLI "gh",
     or the Git credential manager). No token is stored. -NoDownload skips this.

  Optional: -PhoneName "S23" to pick one phone when several are connected.
#>
param([string]$PhoneName = "", [string]$Repo = "mhmdalkhyyt/e-sight", [switch]$NoDownload)
$ErrorActionPreference = "Stop"
[Net.ServicePointManager]::SecurityProtocol = [Net.SecurityProtocolType]::Tls12  # Windows PowerShell 5.1 default is older
$here = Split-Path -Parent $MyInvocation.MyCommand.Path

function Find-Child($folder, [string]$name) {
    foreach ($i in $folder.Items()) { if ($i.Name -eq $name) { return $i } }
    return $null
}

function Wait-PhoneFile($folder, [string]$name, [long]$size, [int]$seconds) {
    for ($t = 0; $t -lt $seconds; $t++) {
        $it = Find-Child $folder $name
        if ($it) {
            $s = $it.ExtendedProperty("Size")
            if (-not $s -or [long]$s -ge $size) { return $true }
        }
        Start-Sleep -Seconds 1
    }
    return $false
}

# --- 0. newest build from GitHub ---------------------------------------------------------
function Get-GitHubToken {
    $gh = Get-Command gh -ErrorAction SilentlyContinue
    if ($gh) {
        $t = (& gh auth token 2>$null)
        if ($LASTEXITCODE -eq 0 -and $t) { return $t.Trim() }
    }
    $git = Get-Command git -ErrorAction SilentlyContinue
    if ($git) {
        # Ask Git's credential manager for the github.com login it already has (never prompts here).
        $env:GCM_INTERACTIVE = "never"; $env:GIT_TERMINAL_PROMPT = "0"
        $out = "protocol=https`nhost=github.com`n`n" | & git credential fill 2>$null
        foreach ($line in $out) { if ($line -like "password=*") { return $line.Substring(9) } }
    }
    return $null
}

if (-not $NoDownload) {
    try {
        $token = Get-GitHubToken
        if (-not $token) {
            Write-Host "No GitHub sign-in found on this PC (gh or Git), skipping the download."
        } else {
            $h = @{ Authorization = "Bearer $token"; "X-GitHub-Api-Version" = "2022-11-28"; "User-Agent" = "esight-phone-sync" }
            $rel = Invoke-RestMethod -Headers $h -Uri "https://api.github.com/repos/$Repo/releases/tags/phone-probe-latest"
            $asset = $rel.assets | Where-Object { $_.name -like "*.apk" } | Select-Object -First 1
            if ($asset) {
                # One file name per build, so the phone's Download folder never holds two builds under one name.
                $stamp = ([datetime]$asset.updated_at).ToUniversalTime().ToString("yyyyMMdd-HHmm")
                $dst = Join-Path $here "esight-probe-gh-$stamp.apk"
            }
            if (-not $asset) {
                Write-Host "The phone-probe-latest release has no APK yet."
            } elseif ((Test-Path $dst) -and (Get-Item $dst).Length -eq $asset.size) {
                Write-Host "GitHub build already downloaded (built $($asset.updated_at))."
            } else {
                Write-Host "Downloading the newest GitHub build (built $($asset.updated_at)) ..."
                $h2 = $h.Clone(); $h2["Accept"] = "application/octet-stream"
                $ProgressPreference = "SilentlyContinue"
                Invoke-WebRequest -UseBasicParsing -Headers $h2 -Uri $asset.url -OutFile "$dst.part"
                Move-Item -Force "$dst.part" $dst
                Write-Host "Saved $dst"
            }
        }
    } catch {
        Write-Host "GitHub download failed ($($_.Exception.Message)); using the APKs already in this folder."
    }
}

$apk = Get-ChildItem -Path $here -Filter "esight-probe*.apk" | Sort-Object LastWriteTime -Descending | Select-Object -First 1
if ($apk) { Write-Host "Newest app build here: $($apk.Name)" } else { Write-Host "No esight-probe*.apk in $here" }

# --- 1a. adb, if available and USB debugging is allowed ----------------------------------
$installed = $false
$adbPath = Join-Path $here "platform-tools\adb.exe"
if (-not (Test-Path $adbPath)) {
    $cmd = Get-Command adb -ErrorAction SilentlyContinue
    $adbPath = if ($cmd) { $cmd.Source } else { $null }
}
if ($apk -and $adbPath) {
    $lines = (& $adbPath devices) -split "`r?`n"
    if ($lines | Where-Object { $_ -match "`tunauthorized" }) {
        Write-Host "The phone asks 'Allow USB debugging?': tap Allow (tick 'Always allow'), then run this again."
        Write-Host "Copying the file instead for now."
    } elseif ($lines | Where-Object { $_ -match "`tdevice\s*$" }) {
        Write-Host "USB debugging is on: installing $($apk.Name) on the phone ..."
        & $adbPath install -r "$($apk.FullName)"
        if ($LASTEXITCODE -eq 0) { $installed = $true; Write-Host "Installed. Open E-sight probe on the phone." }
        else { Write-Host "adb install failed, copying the file instead." }
    } else {
        Write-Host "USB debugging is off or not allowed (fine): copying the file instead."
    }
}

# --- Find the phone's Internal storage through Windows (MTP) --------------------------------
$shell = New-Object -ComObject Shell.Application
$thisPc = $shell.Namespace(17)   # "This PC"
$storage = $null
foreach ($dev in $thisPc.Items()) {
    if ($PhoneName -and $dev.Name -notlike "*$PhoneName*") { continue }
    $f = $null
    try { $f = $dev.GetFolder } catch { continue }
    if ($null -eq $f) { continue }
    $s = Find-Child $f "Internal storage"
    if ($s) { $storage = $s.GetFolder; Write-Host "Phone found: $($dev.Name)"; break }
}
if (-not $storage) {
    Write-Host ""
    Write-Host "Phone not found. Plug it in, unlock it, and set USB to 'File transfer', then run this again."
    exit 1
}
$downloadItem = Find-Child $storage "Download"
if (-not $downloadItem) { Write-Host "No Download folder on the phone?"; exit 1 }
$download = $downloadItem.GetFolder

# --- 1b. copy the APK to Download ---------------------------------------------------------
if ($apk -and -not $installed) {
    if (Find-Child $download $apk.Name) {
        Write-Host "$($apk.Name) is already in the phone's Download folder."
    } else {
        Write-Host "Copying $($apk.Name) to the phone's Download folder (about 76 MB) ..."
        $download.CopyHere($apk.FullName)
        if (Wait-PhoneFile $download $apk.Name $apk.Length 180) {
            Write-Host "Done. On the phone: My Files > Downloads > $($apk.Name) > Install (update)."
        } else {
            Write-Host "Copy did not finish within 3 minutes; check the phone's Download folder."
        }
    }
}

# --- 2. log dumps back to the PC ----------------------------------------------------------
$logsDir = Join-Path $here "logs"
New-Item -ItemType Directory -Force -Path $logsDir | Out-Null
$esightItem = Find-Child $download "E-sight"
if (-not $esightItem) {
    Write-Host "No log dumps on the phone yet (Download\E-sight does not exist)."
} else {
    $dest = $shell.Namespace($logsDir)
    $n = 0
    foreach ($z in $esightItem.GetFolder.Items()) {
        if ($z.Name -notlike "esight-logs-*") { continue }
        $target = Join-Path $logsDir $z.Name
        if (Test-Path $target) { continue }
        $dest.CopyHere($z)
        for ($t = 0; $t -lt 120 -and -not (Test-Path $target); $t++) { Start-Sleep -Seconds 1 }
        $n++
        Write-Host "Copied log dump $($z.Name)"
    }
    Write-Host "$n new log dump(s) copied to $logsDir"
}

# --- 3. "Something's wrong here" reports back to the PC -----------------------------------
# Since v0.15 each report is one zip (report_<date>_<clip>.zip); older versions left a folder of
# pictures. Zips are copied to .\reports\zips and unpacked to .\reports\<date>_<clip>\ (frame.png,
# screen.jpg, report.json, events.txt, before\). Pictures can show people and number plates:
# they stay on the phone and this PC unless you share them.
if ($esightItem) {
    $reportsItem = Find-Child $esightItem.GetFolder "reports"
    if ($reportsItem) {
        $reportsDir = Join-Path $here "reports"
        $zipsDir = Join-Path $reportsDir "zips"
        New-Item -ItemType Directory -Force -Path $zipsDir | Out-Null
        $rdest = $shell.Namespace($reportsDir)
        $zdest = $shell.Namespace($zipsDir)
        $n = 0
        foreach ($r in $reportsItem.GetFolder.Items()) {
            if ($r.Name -like "report_*") {
                # Explorer may hide the .zip extension in Name, so match by prefix.
                $base = $r.Name -replace '\.zip$', ''
                $folder = Join-Path $reportsDir ($base -replace '^report_', '')
                if (Test-Path (Join-Path $folder "report.json")) { continue }
                $zdest.CopyHere($r)
                $zip = $null
                for ($t = 0; $t -lt 120 -and -not $zip; $t++) {
                    Start-Sleep -Seconds 1
                    $zip = Get-ChildItem -Path $zipsDir -Filter "$base.zip" -ErrorAction SilentlyContinue | Select-Object -First 1
                }
                if ($zip) {
                    Start-Sleep -Seconds 1
                    try { Expand-Archive -Path $zip.FullName -DestinationPath $reportsDir -Force; $n++; Write-Host "Copied report $base" }
                    catch { Write-Host "Could not unpack $($zip.Name): $($_.Exception.Message)" }
                } else { Write-Host "Copy of $base did not finish; run this again." }
            } elseif ($r.IsFolder) {
                $target = Join-Path $reportsDir $r.Name
                if (Test-Path (Join-Path $target "report.json")) { continue }
                $rdest.CopyHere($r)
                for ($t = 0; $t -lt 120 -and -not (Test-Path (Join-Path $target "report.json")); $t++) { Start-Sleep -Seconds 1 }
                $n++
                Write-Host "Copied old-style report $($r.Name)"
            }
        }
        Write-Host "$n new report(s) copied to $reportsDir"
    }
}
