# Drives the finished app: pairs, lets it mount M:, then uses the drive with ordinary Windows tools.
$ErrorActionPreference = 'Stop'
Set-Location "$PSScriptRoot/.."
New-Item -ItemType Directory -Force shots, "$env:RUNNER_TEMP/w" | Out-Null
$w = (Resolve-Path "$env:RUNNER_TEMP/w").Path
$log = @()
function Check($what, [scriptblock]$test) {
    try { $r = & $test; if ($r -eq $false) { throw 'was false' }; $script:log += "ok    $what" }
    catch { $script:log += "FAIL  $what : $($_.Exception.Message)"; Write-Host "::error::$what : $($_.Exception.Message)"; $script:failed = $true }
    Write-Host $script:log[-1]
}
function Until($sec, [scriptblock]$t) { $end = (Get-Date).AddSeconds($sec); while ((Get-Date) -lt $end) { if (& $t) { return $true }; Start-Sleep -Milliseconds 500 }; $false }
function Shot($name) {
    Add-Type -AssemblyName System.Windows.Forms, System.Drawing
    $b = [Windows.Forms.Screen]::PrimaryScreen.Bounds; $i = New-Object Drawing.Bitmap $b.Width, $b.Height
    [Drawing.Graphics]::FromImage($i).CopyFromScreen(0, 0, 0, 0, $i.Size); $i.Save("$PWD/shots/$name.png")
}
$env:DIRDUO_PEER_NAME = 'Living room tablet'
$bash = 'C:/Program Files/Git/bin/bash.exe'
Start-Process $bash -ArgumentList 'testpeer/run.sh', $w.Replace('\', '/'), '8687' -RedirectStandardOutput "$w/peer.log" -RedirectStandardError "$w/peer.err" -WindowStyle Hidden
if (-not (Until 180 { (Test-Path "$w/peer.log") -and (Select-String -Quiet READY "$w/peer.log") })) { Get-Content "$w/peer.err"; throw 'test phone never started' }

$env:DIRDUO_DATA = "$w/data"
Start-Process ./DirDuoDrive.exe; Start-Sleep 6; Shot 'first-start'
Stop-Process -Name DirDuoDrive -Force; Start-Sleep 1; Remove-Item -Recurse -Force "$w/data" -ErrorAction SilentlyContinue
go run ./testpeer/mkconfig 127.0.0.1:8687 M:
Start-Process ./DirDuoDrive.exe
Check 'mounts by itself' { Until 60 { Test-Path 'M:\' } }
if ($failed) { Shot 'no-mount'; $log | Set-Content shots/e2e.txt; exit 1 }
$m = 'M:\Internal storage'; $p = "$w/phone"
Check 'lists the storage' { (Get-ChildItem M:\).Name -eq 'Internal storage' }
Check 'shows free space' { $d = [IO.DriveInfo]'M'; $d.TotalSize -gt 0 -and $d.AvailableFreeSpace -gt 0 -and $d.DriveType -eq 'Network' }

$big = "$w/big.bin"; $bytes = New-Object byte[] 80MB; (New-Object Random 5).NextBytes($bytes); [IO.File]::WriteAllBytes($big, $bytes); (Get-Item $big).LastWriteTime = '2020-02-03 04:05:06'
Check 'copies a big file over' { $t = Measure-Command { Copy-Item $big $m }; Write-Host ("      80 MB in {0:n1} s" -f $t.TotalSeconds); Until 10 { (Test-Path "$p/big.bin") -and (Get-FileHash "$p/big.bin").Hash -eq (Get-FileHash $big).Hash } }
Check 'keeps its date' { [Math]::Abs(((Get-Item "$p/big.bin").LastWriteTime - [datetime]'2020-02-03 04:05:06').TotalSeconds) -lt 3 }
Check 'copies it back' { Copy-Item "$m/big.bin" "$w/back.bin"; (Get-FileHash "$w/back.bin").Hash -eq (Get-FileHash $big).Hash }
Check 'explorer copy (shell)' { $s = New-Object -ComObject Shell.Application; $s.Namespace($m).CopyHere((Resolve-Path $big).Path.Replace('big.bin', 'back.bin'), 1556); Until 40 { (Test-Path "$p/back.bin") -and (Get-Item "$p/back.bin").Length -eq 80MB -and (Get-FileHash "$p/back.bin").Hash -eq (Get-FileHash $big).Hash } }

New-Item -ItemType Directory "$w/tree/a/b c/ü" -Force | Out-Null
1..150 | ForEach-Object { Set-Content "$w/tree/a/b c/f$_.txt" ("line $_ " * $_) }; Set-Content "$w/tree/a/b c/ü/日本.txt" 'deep'
Check 'robocopy a tree' { robocopy "$w/tree" "$m/tree" /E /NFL /NDL /NJH /NJS | Out-Null; if ($LASTEXITCODE -ge 8) { throw "robocopy $LASTEXITCODE" }; Start-Sleep 2
    $a = Get-ChildItem -Recurse -File "$w/tree" | Get-FileHash | ForEach-Object Hash | Sort-Object; $b = Get-ChildItem -Recurse -File "$p/tree" | Get-FileHash | ForEach-Object Hash | Sort-Object; $a.Count -eq 151 -and -not (Compare-Object $a $b) }
Check 'robocopy again skips everything' { $o = robocopy "$w/tree" "$m/tree" /E /NFL /NDL /NJH /FFT; $LASTEXITCODE -eq 0 }
Check 'write, append, read' { Set-Content "$m/n.txt" 'one'; Add-Content "$m/n.txt" 'two'; (Get-Content "$m/n.txt") -join ',' -eq 'one,two' }
Check 'rename' { Rename-Item "$m/n.txt" 'N2.txt'; Until 5 { (Test-Path "$p/N2.txt") -and -not (Test-Path "$p/n.txt") } }
Check 'refuses to rename onto another file' { Set-Content "$m/o.txt" 'other'; try { Rename-Item "$m/N2.txt" 'o.txt' -ErrorAction Stop; $false } catch { (Get-Content "$m/o.txt") -eq 'other' } }
Check 'save the way Office does (ReplaceFile)' { Set-Content "$m/doc.tmp" 'v2'; Set-Content "$m/doc.txt" 'v1'; [IO.File]::Replace("$m/doc.tmp", "$m/doc.txt", "$m/doc.bak"); (Get-Content "$m/doc.txt") -eq 'v2' -and (Get-Content "$m/doc.bak") -eq 'v1' -and -not (Test-Path "$m/doc.tmp") }
Check 'move over an old file' { Set-Content "$m/new.tmp" 'v3'; Move-Item -Force "$m/new.tmp" "$m/doc.txt"; Until 5 { (Get-Content "$p/doc.txt") -eq 'v3' } }
Check 'patch the middle' { $f = [IO.File]::OpenWrite("$m/big.bin"); $f.Position = 50MB; $f.Write([byte[]](1, 2, 3, 4), 0, 4); $f.Close(); [Array]::Copy([byte[]](1, 2, 3, 4), 0, $bytes, 50MB, 4)
    [IO.File]::WriteAllBytes("$w/want.bin", $bytes); (Until 30 { (Get-Item "$p/big.bin" -ErrorAction SilentlyContinue).LastWriteTime.Year -gt 2020 }) -and (Get-FileHash "$p/big.bin").Hash -eq (Get-FileHash "$w/want.bin").Hash }
Check 'changes made on the phone show up' { Set-Content "$p/from phone.txt" 'hi'; Until 10 { (Get-ChildItem $m).Name -contains 'from phone.txt' } }
Check 'keeps upper and lower case' { (Get-Item 'M:\INTERNAL storage\N2.TXT').Exists -and -not (Compare-Object -CaseSensitive (Get-ChildItem -Recurse "$w/tree").Name (Get-ChildItem -Recurse "$p/tree").Name) }
Check 'delete a full tree' { Remove-Item -Recurse -Force "$m/tree"; -not (Test-Path "$p/tree") }
Check 'leaves no scraps' { -not (Get-ChildItem -Recurse -Force $p | Where-Object Name -match 'ddpart|ddold') -and -not (Get-ChildItem "$w/data/sending" -ErrorAction SilentlyContinue) }
Check 'nothing got lost' { -not (Get-ChildItem "$w/data/Unsent files" -ErrorAction SilentlyContinue) }
Start-Process explorer.exe 'M:\'; Start-Sleep 5; Shot 'explorer'
Check 'read only is respected' { Set-Content "$w/control" 'READ'; try { [IO.File]::WriteAllText("$m/no.txt", 'x'); $false } catch { -not (Test-Path "$p/no.txt") -and (Get-Content "$m/doc.txt") -eq 'v3' } }
Get-Process explorer -ErrorAction SilentlyContinue | Stop-Process -Force; Start-Sleep 2
Check 'lets go when the device leaves' { Set-Content "$w/control" 'NONE'; Until 90 { -not (Test-Path 'M:\') } }
Start-Sleep 2; Shot 'away'
Check 'comes back by itself' { Set-Content "$w/control" 'FULL'; Until 60 { Test-Path "$m/doc.txt" } }
# a drive worth photographing for the README
Get-ChildItem $p | Remove-Item -Recurse -Force; foreach ($d in 'Camera', 'Documents', 'Movies', 'Music', 'Screenshots') { New-Item -ItemType Directory "$p/$d" | Out-Null }; Set-Content "$p/Shopping list.txt" ('milk ' * 90); [IO.File]::WriteAllBytes("$p/Road trip.mp4", (New-Object byte[] 9MB))
(New-Object -ComObject Shell.Application).MinimizeAll(); Start-Sleep 2
Start-Process explorer.exe $m; Start-Sleep 6; Shot 'readme-explorer'
Start-Process ./DirDuoDrive.exe; Start-Sleep 3
Check 'a second start only shows the first' { @(Get-Process DirDuoDrive).Count -eq 1 }
Shot 'mounted'
$log | Set-Content shots/e2e.txt; Copy-Item "$w/peer.log" shots/ -ErrorAction SilentlyContinue
if ($failed) { exit 1 }
