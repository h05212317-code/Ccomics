# Ccomics PC 서버 2.0: 지정한 폴더들을 읽기 전용 WebDAV로 엽니다.
# - 기본은 127.0.0.1(Tailscale Funnel 경유)로 바인딩하며, 설정에서 LAN 직결을 켜면 집 Wi-Fi 직결(0.0.0.0)을 함께 허용합니다.
# - .ccomics/index.json 경량 인덱스 및 .ccomics/covers/ 사전 생성 표지를 서빙합니다.
# 설정: 이 폴더의 data\config.json  (folders, user, pass, port, host, lanEnabled) — 비밀번호가 있어 git에 올리지 않음
# rclone 설정 파일(구글 드라이브 등)은 읽지도 바꾸지도 않습니다(--config 미사용, 환경 변수로만 원격 정의).
param([switch]$Init, [string]$LogLevel = 'NOTICE')

$ErrorActionPreference = 'Stop'
$dir = Join-Path $PSScriptRoot 'data'
$metaDir = Join-Path $dir 'meta'
$configPath = Join-Path $dir 'config.json'
New-Item -ItemType Directory -Force $metaDir | Out-Null

function Resolve-RclonePath {
  $candidates = @()
  $progMatches = Get-ChildItem -Path 'C:\Programs' -Directory -Filter 'rclone*' -ErrorAction SilentlyContinue |
    Sort-Object Name -Descending
  foreach ($d in $progMatches) {
    $exe = Join-Path $d.FullName 'rclone.exe'
    if (Test-Path -LiteralPath $exe) { $candidates += $exe }
  }
  $inPath = Get-Command 'rclone.exe' -ErrorAction SilentlyContinue
  if ($inPath) { $candidates += $inPath.Source }
  $fallback = 'C:\Programs\rclone-v1.76.0-windows-amd64\rclone.exe'
  if (Test-Path -LiteralPath $fallback) { $candidates += $fallback }
  if ($candidates.Count -eq 0) { throw 'rclone.exe를 찾을 수 없습니다. C:\Programs\rclone-* 또는 PATH에 설치하세요.' }
  return $candidates[0]
}

function Get-SafeUpstreamName([string]$folder, [hashtable]$used) {
  $trimmed = $folder.Trim().TrimEnd('\', '/')
  if ($trimmed -match '^[A-Za-z]:$') {
    $base = 'Drive_' + $trimmed.Substring(0, 1).ToUpperInvariant()
  } else {
    $leaf = Split-Path $trimmed -Leaf
    if ([string]::IsNullOrWhiteSpace($leaf)) { $leaf = 'Comics' }
    $base = [regex]::Replace($leaf, '[:="\\/*?<>|]+', '_').Trim()
    if ([string]::IsNullOrWhiteSpace($base) -or $base.StartsWith('.')) { $base = 'Comics' }
  }
  $name = $base
  $n = 2
  while ($used.ContainsKey($name)) {
    $name = "${base}${n}"
    $n++
  }
  $used[$name] = $true
  return $name
}

if (-not (Test-Path $configPath)) {
  $bytes = New-Object byte[] 24
  [Security.Cryptography.RandomNumberGenerator]::Create().GetBytes($bytes)
  $pass = ([Convert]::ToBase64String($bytes)).Replace('+', 'A').Replace('/', 'B').Replace('=', '')
  $cfg = [ordered]@{ port = 17820; user = 'ccomics'; pass = $pass; lanEnabled = $false; folders = @('X:\COMICS\테스트') }
  $cfg | ConvertTo-Json | Out-File -Encoding utf8 $configPath
}
if ($Init) { return }

$rclone = Resolve-RclonePath
$cfg = Get-Content -Raw -Encoding UTF8 $configPath | ConvertFrom-Json
$names = @{}
$upstreams = [System.Collections.Generic.List[string]]::new()
foreach ($folder in @($cfg.folders)) {
  if ([string]::IsNullOrWhiteSpace($folder)) { continue }
  $safeName = Get-SafeUpstreamName $folder $names
  $cleanFolder = $folder.Trim()
  $upstreams.Add('"' + $safeName + '=' + $cleanFolder + '"')
}
# 경량 JSON 인덱스 및 사전 생성 표지용 숨김 메타 경로(.ccomics)
$upstreams.Add('".ccomics=' + $metaDir + '"')

# 설정 파일 대신 환경 변수로만 'ccomicslib' 원격을 정의합니다.
$env:RCLONE_CONFIG_CCOMICSLIB_TYPE = 'combine'
$env:RCLONE_CONFIG_CCOMICSLIB_UPSTREAMS = ($upstreams -join ' ')
$env:RCLONE_USER = $cfg.user
$env:RCLONE_PASS = $cfg.pass

$lanEnabled = $false
if ($cfg.PSObject.Properties.Name -contains 'lanEnabled') {
  $lanEnabled = [bool]$cfg.lanEnabled
}
$bindHost = if ($lanEnabled) { '0.0.0.0' } else { '127.0.0.1' }

"$(Get-Date -Format s) 시작: rclone=$rclone 바인드=${bindHost}:$($cfg.port) 폴더=$($env:RCLONE_CONFIG_CCOMICSLIB_UPSTREAMS)" |
  Out-File -Append -Encoding utf8 (Join-Path $dir 'launcher.log')

# 이미 실행 중이면(포트 사용 중) 두 번 띄우지 않습니다.
if (Get-NetTCPConnection -State Listen -LocalPort $cfg.port -ErrorAction SilentlyContinue) { return }

# 경량 JSON 인덱스 + 표지 썸네일을 백그라운드로 갱신해 rclone 기동을 지연시키지 않습니다.
$indexScript = Join-Path $PSScriptRoot 'build-index.ps1'
if (Test-Path -LiteralPath $indexScript) {
  Start-Process -FilePath 'powershell.exe' -WindowStyle Hidden `
    -ArgumentList @('-NoProfile', '-ExecutionPolicy', 'Bypass', '-File', $indexScript) | Out-Null
}

# rclone이 꺼지거나(드라이브가 아직 안 붙은 부팅 직후 등) 실패하면 10초 뒤 다시 띄웁니다.
$ErrorActionPreference = 'Continue'
while ($true) {
  & $rclone serve webdav 'ccomicslib:' `
    --config /notfound `
    --addr "${bindHost}:$($cfg.port)" `
    --baseurl /ccomics `
    --read-only `
    --include '*.{zip,cbz,pdf,7z,cb7}' `
    --include '.ccomics/**' `
    --ignore-case `
    --dir-cache-time 30s `
    --poll-interval 0 `
    --log-file (Join-Path $dir 'server.log') `
    --log-level $LogLevel
  Start-Sleep -Seconds 10
}
