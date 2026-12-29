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
function Need($what, [scriptblock]$test) {
    $ok = $false; try { $ok = & $test } catch { $what += " : $($_.Exception.Message)" }
    if ($ok) { Write-Host "ok    $what" } else { Write-Host "::error::update: $what"; Shot 'update-failed'; exit 1 }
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
$srv = Start-Process python -ArgumentList '-m', 'http.server', '8099', '--bind', '127.0.0.1', '--directory', "$env:RUNNER_TEMP/srv" -PassThru -WindowStyle Hidden
$env:DIRDUO_DATA = "$w/data"
$exe = (Resolve-Path ./old/DirDuoDrive.exe).Path
$new = (Get-FileHash ./DirDuoDrive.exe).Hash
$first = Start-Process $exe -PassThru
Need 'the old version mounts' { Until 60 { Test-Path 'M:\' } }
Need 'finds the new version by itself' { Until 60 { Button 'Update now' } }
Shot 'update-ready'
$f = [IO.File]::Open('M:\Internal storage\Shopping list.txt', 'Open', 'Read', 'ReadWrite')
Need 'waits while a file is open' { (Button 'Update now').GetCurrentPattern([Windows.Automation.InvokePattern]::Pattern).Invoke(); Start-Sleep 8; -not $first.HasExited -and (Get-FileHash $exe).Hash -ne $new -and (Test-Path 'M:\') }
Shot 'update-busy'
$f.Close(); Start-Sleep 3
Need 'updates' { (Button 'Update now').GetCurrentPattern([Windows.Automation.InvokePattern]::Pattern).Invoke(); Until 90 { $first.HasExited -and (Get-FileHash $exe).Hash -eq $new } }
Need 'the new one runs and mounts' { (Until 60 { @(Get-Process DirDuoDrive -ErrorAction SilentlyContinue).Count -eq 1 }) -and (Until 60 { Test-Path 'M:\Internal storage' }) }
Need 'nothing left behind' { Until 40 { -not (Get-ChildItem ./old | Where-Object Name -ne 'DirDuoDrive.exe') -and -not (Test-Path "$w/data/update.exe") } }
Shot 'update-done'
Stop-Process $srv -Force
