# An older DirDuo Drive, with M: mounted, finds this version, gets told to update, and comes back as it.
$ErrorActionPreference = 'Stop'
Set-Location "$PSScriptRoot/.."
$w = "$env:RUNNER_TEMP/w"
function Until($sec, [scriptblock]$t) { $end = (Get-Date).AddSeconds($sec); while ((Get-Date) -lt $end) { if (& $t) { return $true }; Start-Sleep -Milliseconds 500 }; $false }
function Shot($name) {
    Add-Type -AssemblyName System.Windows.Forms, System.Drawing
    $b = [Windows.Forms.Screen]::PrimaryScreen.Bounds; $i = New-Object Drawing.Bitmap $b.Width, $b.Height
    [Drawing.Graphics]::FromImage($i).CopyFromScreen(0, 0, 0, 0, $i.Size); $i.Save("$PWD/shots/$name.png")
}
function Why {
    Get-Content "$w/srv.err" -ErrorAction SilentlyContinue | Select-Object -Last 12
    Get-ChildItem ./old, "$w/data" | ForEach-Object FullName
    "last check: $((Get-Content "$w/data/config.json" -Raw | ConvertFrom-Json).lastCheck)"
    foreach ($p in Get-Process DirDuoDrive -ErrorAction SilentlyContinue) {
        foreach ($win in $A::RootElement.FindAll('Children', (New-Object Windows.Automation.PropertyCondition $A::ProcessIdProperty, $p.Id))) {
            "window '$($win.Current.Name)': " + (($win.FindAll('Descendants', [Windows.Automation.Condition]::TrueCondition) | ForEach-Object { $_.Current.Name } | Where-Object { $_ } | Select-Object -First 60) -join ' | ')
        }
    }
}
function Press($text) { (Button $text).GetCurrentPattern([Windows.Automation.InvokePattern]::Pattern).Invoke() }
function Need($what, [scriptblock]$test) {
    $ok = $false; try { $ok = & $test } catch { $what += " : $($_.Exception.Message)" }
    if ($ok) { Write-Host "ok    $what" } else { Write-Host "::error::update: $what"; Shot 'update-failed'; Why; exit 1 }
}
Add-Type -AssemblyName UIAutomationClient, UIAutomationTypes
$A = [Windows.Automation.AutomationElement]
function Button($text) {
    foreach ($p in Get-Process DirDuoDrive -ErrorAction SilentlyContinue) {
        $win = $A::RootElement.FindFirst('Children', (New-Object Windows.Automation.PropertyCondition $A::ProcessIdProperty, $p.Id))
        if ($win) { $b = $win.FindFirst('Descendants', (New-Object Windows.Automation.PropertyCondition $A::NameProperty, $text)); if ($b) { return $b } }
    }
}
Get-Process DirDuoDrive -ErrorAction SilentlyContinue | Stop-Process -Force; Start-Sleep 3
(New-Object -ComObject Shell.Application).MinimizeAll()
$srv = Start-Process python -ArgumentList '-m', 'http.server', '8099', '--bind', '127.0.0.1', '--directory', "$env:RUNNER_TEMP/srv" -PassThru -WindowStyle Hidden -RedirectStandardError "$w/srv.err"
$env:WEBVIEW2_ADDITIONAL_BROWSER_ARGUMENTS = '--force-renderer-accessibility' # or the buttons stay invisible to a script
$env:DIRDUO_DATA = "$w/data"
$exe = (Resolve-Path ./old/DirDuoDrive.exe).Path
$new = (Get-FileHash ./DirDuoDrive.exe).Hash
$first = Start-Process $exe -PassThru
Need 'the old version mounts' { Until 60 { Test-Path 'M:\' } }
# Today's look by itself already happened in the test before this one.
Need 'finds the new version when asked' { (Until 60 { Button 'Check for updates' }) -and $(Press 'Check for updates'; Until 30 { Button 'Update now' }) }
Shot 'update-ready'
$f = [IO.File]::Open('M:\Internal storage\Shopping list.txt', 'Open', 'Read', 'ReadWrite')
Need 'waits while a file is open' { Press 'Update now'; Start-Sleep 8; -not $first.HasExited -and (Get-FileHash $exe).Hash -ne $new -and (Test-Path 'M:\') }
Shot 'update-busy'
$f.Close(); Start-Sleep 3
Need 'updates' { Press 'Update now'; Until 90 { $first.HasExited -and (Get-FileHash $exe).Hash -eq $new } }
Need 'the new one runs and mounts' { (Until 60 { @(Get-Process DirDuoDrive -ErrorAction SilentlyContinue).Count -eq 1 }) -and (Until 60 { Test-Path 'M:\Internal storage' }) }
Need "nothing left behind" { Until 60 { -not (Get-ChildItem ./old | Where-Object Name -ne 'DirDuoDrive.exe') -and -not (Test-Path "$w/data/update.exe") } }
Shot 'update-done'
Stop-Process $srv -Force
