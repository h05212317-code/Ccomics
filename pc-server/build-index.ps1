# Ccomics PC 서버 2.0 경량 JSON 인덱스 + 표지 썸네일 사전 생성기
# pc-server\data\meta\index.json 및 covers\<hash>.jpg 를 생성해 앱 새로고침을 0.1~0.3초로 단축합니다.
param([switch]$SkipCovers)

$ErrorActionPreference = 'Stop'
$dir = Join-Path $PSScriptRoot 'data'
$configPath = Join-Path $dir 'config.json'
$metaDir = Join-Path $dir 'meta'
$coversDir = Join-Path $metaDir 'covers'
$indexPath = Join-Path $metaDir 'index.json'

if (-not (Test-Path $configPath)) { return }
New-Item -ItemType Directory -Force $coversDir | Out-Null

Add-Type -AssemblyName System.IO.Compression.FileSystem
Add-Type -AssemblyName System.Drawing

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

function Get-PathHash([string]$relPath) {
  $sha = [Security.Cryptography.SHA1]::Create()
  try {
    $bytes = [Text.Encoding]::UTF8.GetBytes($relPath)
    $hash = $sha.ComputeHash($bytes)
    return ([BitConverter]::ToString($hash).Replace('-', '').ToLowerInvariant()).Substring(0, 16)
  } finally {
    $sha.Dispose()
  }
}

function Is-ImageName([string]$name) {
  if ([string]::IsNullOrWhiteSpace($name)) { return $false }
  $norm = $name.Replace('\', '/')
  if ($norm -match '(^|/)__MACOSX/' -or ($norm -split '/')[-1].StartsWith('.')) { return $false }
  return $norm -match '\.(jpg|jpeg|png|webp|bmp|gif)$'
}

function Try-BuildZipCover([string]$zipPath, [string]$outJpg) {
  try {
    $archive = [IO.Compression.ZipFile]::OpenRead($zipPath)
    try {
      $imgs = @($archive.Entries | Where-Object { $_.Length -gt 0 -and (Is-ImageName $_.FullName) } | Sort-Object FullName)
      if ($imgs.Count -eq 0) { return $false }
      $entry = $imgs[0]
      $ms = New-Object IO.MemoryStream
      try {
        $s = $entry.Open()
        try { $s.CopyTo($ms) } finally { $s.Dispose() }
        $ms.Position = 0
        $src = [Drawing.Image]::FromStream($ms, $false, $false)
        try {
          $maxW = 320; $maxH = 480
          $ratio = [Math]::Min(1.0, [Math]::Min($maxW / [double]$src.Width, $maxH / [double]$src.Height))
          $nw = [Math]::Max(1, [int][Math]::Round($src.Width * $ratio))
          $nh = [Math]::Max(1, [int][Math]::Round($src.Height * $ratio))
          $bmp = New-Object Drawing.Bitmap($nw, $nh)
          try {
            $g = [Drawing.Graphics]::FromImage($bmp)
            try {
              $g.InterpolationMode = [Drawing.Drawing2D.InterpolationMode]::HighQualityBicubic
              $g.DrawImage($src, 0, 0, $nw, $nh)
            } finally { $g.Dispose() }
            $codec = [Drawing.Imaging.ImageCodecInfo]::GetImageEncoders() | Where-Object { $_.MimeType -eq 'image/jpeg' } | Select-Object -First 1
            $ep = New-Object Drawing.Imaging.EncoderParameters(1)
            $ep.Param[0] = New-Object Drawing.Imaging.EncoderParameter([Drawing.Imaging.Encoder]::Quality, [long]80)
            $tmpImg = "$outJpg.tmp"
            $bmp.Save($tmpImg, $codec, $ep)
            Move-Item -Force -LiteralPath $tmpImg -Destination $outJpg
            return $true
          } finally { $bmp.Dispose() }
        } finally { $src.Dispose() }
      } finally { $ms.Dispose() }
    } finally { $archive.Dispose() }
  } catch {
    return $false
  }
}

$cfg = Get-Content -Raw -Encoding UTF8 $configPath | ConvertFrom-Json
$prevByPath = @{}
if (Test-Path $indexPath) {
  try {
    $prev = Get-Content -Raw -Encoding UTF8 $indexPath | ConvertFrom-Json
    foreach ($it in @($prev.files)) {
      if ($it.path) { $prevByPath[[string]$it.path] = $it }
    }
  } catch {}
}

$usedNames = @{}
$items = New-Object System.Collections.Generic.List[object]
$validCovers = @{}
$allowedExts = @('.zip', '.cbz', '.pdf', '.7z', '.cb7')
$epoch = [DateTime]::new(1970, 1, 1, 0, 0, 0, [DateTimeKind]::Utc)

foreach ($rawFolder in @($cfg.folders)) {
  if ([string]::IsNullOrWhiteSpace($rawFolder)) { continue }
  $upName = Get-SafeUpstreamName $rawFolder $usedNames
  if (-not (Test-Path -LiteralPath $rawFolder)) { continue }
  $rootFull = (Resolve-Path -LiteralPath $rawFolder).Path.TrimEnd('\')
  $rootPrefixLen = $rootFull.Length + 1
  try {
    $files = [IO.Directory]::EnumerateFiles($rootFull, '*.*', [IO.SearchOption]::AllDirectories)
    foreach ($fullPath in $files) {
      $ext = [IO.Path]::GetExtension($fullPath).ToLowerInvariant()
      if ($allowedExts -notcontains $ext) { continue }
      $fi = New-Object IO.FileInfo($fullPath)
      if (-not $fi.Exists) { continue }
      $relSub = $fullPath.Substring($rootPrefixLen).Replace('\', '/')
      $relPath = "$upName/$relSub"
      $mtime = [long]($fi.LastWriteTimeUtc - $epoch).TotalMilliseconds
      $coverName = ''
      if (-not $SkipCovers -and ($ext -eq '.zip' -or $ext -eq '.cbz')) {
        $hash = Get-PathHash $relPath
        $candCover = "$hash.jpg"
        $coverPath = Join-Path $coversDir $candCover
        $prevItem = $prevByPath[$relPath]
        $unchanged = ($null -ne $prevItem) -and ([long]$prevItem.size -eq $fi.Length) -and ([Math]::Abs([long]$prevItem.mtime - $mtime) -le 2000) -and (Test-Path -LiteralPath $coverPath)
        if ($unchanged) {
          $coverName = $candCover
        } elseif (Try-BuildZipCover $fullPath $coverPath) {
          $coverName = $candCover
        }
        if ($coverName) { $validCovers[$coverName] = $true }
      }
      $items.Add([ordered]@{
        path = $relPath
        size = [long]$fi.Length
        mtime = $mtime
        cover = $coverName
      })
    }
  } catch {}
}

# 사라진 파일의 고아 표지 정리
Get-ChildItem -LiteralPath $coversDir -Filter '*.jpg' -ErrorAction SilentlyContinue | ForEach-Object {
  if (-not $validCovers.ContainsKey($_.Name)) {
    Remove-Item -LiteralPath $_.FullName -Force -ErrorAction SilentlyContinue
  }
}

$doc = [ordered]@{
  version = 1
  generatedAt = [long]([DateTime]::UtcNow - $epoch).TotalMilliseconds
  count = $items.Count
  files = $items
}
$json = $doc | ConvertTo-Json -Depth 4 -Compress
$tmpPath = "$indexPath.tmp"
[IO.File]::WriteAllText($tmpPath, $json, [Text.UTF8Encoding]::new($false))
Move-Item -Force -LiteralPath $tmpPath -Destination $indexPath
