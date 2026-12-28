<#
  Makes the permanent key that signs DirDuo for Android, on your own PC, and helps you hand it to GitHub.
  For whoever publishes the app. Needs nothing installed; works in the PowerShell that comes with Windows.

  Whoever has this key can publish updates that phones accept as DirDuo. Lose it, and nobody can, you included.
#>
param([string]$Folder = (Join-Path ([Environment]::GetFolderPath('MyDocuments')) 'DirDuo signing key'), [switch]$NoGitHub)
$ErrorActionPreference = 'Stop'
$pfx = Join-Path $Folder 'dirduo-signing-key.pfx'
$txt = Join-Path $Folder 'password.txt'

if (Test-Path $pfx) {
    Write-Host "`nUsing the key you already have: $pfx" -ForegroundColor Yellow
    $password = (Get-Content $txt -Raw).Trim()
} else {
    New-Item -ItemType Directory -Force $Folder | Out-Null
    $chars = 'abcdefghjkmnpqrstuvwxyzABCDEFGHJKMNPQRSTUVWXYZ23456789'.ToCharArray()
    $rng = [Security.Cryptography.RandomNumberGenerator]::Create(); $b = New-Object byte[] 1; $password = ''
    while ($password.Length -lt 32) { $rng.GetBytes($b); if ($b[0] -lt 216) { $password += $chars[$b[0] % 54] } }
    Write-Host "`nMaking the key. This takes a few seconds."
    $rsa = New-Object Security.Cryptography.RSACng 4096
    $req = New-Object Security.Cryptography.X509Certificates.CertificateRequest 'CN=DirDuo for Android, O=MonroeWorld LLC', $rsa, ([Security.Cryptography.HashAlgorithmName]::SHA256), ([Security.Cryptography.RSASignaturePadding]::Pkcs1)
    $now = [DateTimeOffset]::UtcNow
    $cert = $req.CreateSelfSigned($now.AddDays(-1), $now.AddYears(40))
    # The password is written first: a key without its password would be useless.
    [IO.File]::WriteAllText($txt, $password)
    [IO.File]::WriteAllBytes($pfx, $cert.Export([Security.Cryptography.X509Certificates.X509ContentType]::Pfx, $password))
    Write-Host "Saved in: $Folder" -ForegroundColor Green
}
$check = New-Object Security.Cryptography.X509Certificates.X509Certificate2 $pfx, $password
$sha = [Security.Cryptography.SHA256]::Create().ComputeHash($check.RawData)
Write-Host "Fingerprint (safe to share): $(-join ($sha | ForEach-Object { $_.ToString('x2') }))"
if ($NoGitHub) { return }

$page = 'https://github.com/darkuni/dirduo-android/settings/secrets/actions/new'
foreach ($s in @(@('DIRDUO_KEYSTORE_BASE64', [Convert]::ToBase64String([IO.File]::ReadAllBytes($pfx))), @('DIRDUO_KEYSTORE_PASSWORD', $password))) {
    Write-Host "`nGitHub secret: $($s[0])" -ForegroundColor Cyan
    Set-Clipboard $s[0]; Start-Process $page
    Read-Host '  1. The NAME is on your clipboard. Paste it into Name, then press Enter here'
    Set-Clipboard $s[1]
    Read-Host '  2. Now the SECRET is on your clipboard. Paste it into Secret, click Add secret, then press Enter here'
}
Set-Clipboard ' '
Write-Host "`nDone. Now back up this folder in two other places, such as a USB stick and your password manager:" -ForegroundColor Green
Write-Host "  $Folder"
Start-Process explorer.exe "`"$Folder`""
