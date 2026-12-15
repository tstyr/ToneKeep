param(
    [string]$BuildDir,
    [switch]$SkipInstaller,
    [switch]$WinUI,
    [string]$WinUIStage,
    [string]$OutputRoot
)
$ErrorActionPreference = 'Stop'
$projectRoot = Split-Path $PSScriptRoot -Parent
if (-not $BuildDir) { $BuildDir = Join-Path $projectRoot 'out/msvc' }
$stageDir = Join-Path $projectRoot 'out/package'
$version = '0.1.0'
if ($WinUI) {
    $stageDir = if ($WinUIStage) { (Resolve-Path -LiteralPath $WinUIStage).Path } else { Join-Path $projectRoot 'out/winui-x64' }
    $version = '0.4.0'
}
if (-not $OutputRoot) { $OutputRoot = Join-Path $projectRoot 'out' }
$distributionDir = Join-Path $OutputRoot 'distribution'
New-Item -ItemType Directory -Force $stageDir,$distributionDir | Out-Null
if (-not $WinUI) {
    cmake --install $BuildDir --prefix $stageDir
    if ($LASTEXITCODE) { throw 'Cannot stage application.' }
}
if (-not (Test-Path -LiteralPath (Join-Path $stageDir 'ToneKeep.exe'))) { throw 'Build the application before packaging.' }
# Verify the complete runtime immediately before packaging.
$manifest = Get-Content (Join-Path $stageDir 'tools/SHA256SUMS.json') -Raw | ConvertFrom-Json
foreach ($entry in $manifest.PSObject.Properties) {
    $actual = (Get-FileHash -Algorithm SHA256 -LiteralPath (Join-Path $stageDir "tools/$($entry.Name)")).Hash.ToLowerInvariant()
    if ($actual -ne $entry.Value) { throw "Runtime hash mismatch: $($entry.Name)" }
}
$portableDir = Join-Path $OutputRoot 'portable/ToneKeep'
New-Item -ItemType Directory -Force $portableDir | Out-Null
Get-ChildItem -LiteralPath $stageDir | Copy-Item -Destination $portableDir -Recurse -Force
New-Item -ItemType File -Force (Join-Path $portableDir 'portable.mode') | Out-Null
$zipPath = Join-Path $distributionDir "ToneKeep-$version-windows-x64-portable.zip"
$tempZip = "$zipPath.$([guid]::NewGuid().ToString('N')).part"
[IO.Compression.ZipFile]::CreateFromDirectory($portableDir, $tempZip, [IO.Compression.CompressionLevel]::Fastest, $true)
[IO.File]::Move($tempZip, $zipPath, $true)
if (-not $SkipInstaller) {
    $candidates = @("${env:ProgramFiles(x86)}/Inno Setup 6/ISCC.exe", "$env:LOCALAPPDATA/Programs/Inno Setup 6/ISCC.exe")
    $compiler = $candidates | Where-Object { Test-Path -LiteralPath $_ } | Select-Object -First 1
    if (-not $compiler) { throw 'Install Inno Setup 6 to generate the per-user installer.' }
    & $compiler "/DAppVersion=$version" "/DStageDir=$stageDir" "/DOutputDir=$distributionDir" (Join-Path $projectRoot 'installer/ToneKeep.iss')
    if ($LASTEXITCODE) { throw 'Installer compilation failed.' }
}
$checksums = Get-ChildItem -LiteralPath $distributionDir -File | Where-Object Extension -In '.exe','.zip' | ForEach-Object {
    (Get-FileHash -Algorithm SHA256 -LiteralPath $_.FullName).Hash.ToLowerInvariant() + '  ' + $_.Name
}
[IO.File]::WriteAllLines((Join-Path $distributionDir 'SHA256SUMS.txt'), $checksums, [Text.UTF8Encoding]::new($false))
Get-ChildItem -LiteralPath $distributionDir | Select-Object Name,Length
