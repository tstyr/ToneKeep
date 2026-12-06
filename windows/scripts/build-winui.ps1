param(
    [string]$NativeBuild,
    [string]$Output,
    [switch]$NoNativeBuild,
    [switch]$NoTools
)
$ErrorActionPreference = 'Stop'
$project = Split-Path $PSScriptRoot -Parent
if (-not $NativeBuild) { $NativeBuild = Join-Path $project 'out/msvc' }
if (-not $Output) { $Output = Join-Path $project 'out/winui-x64' }
if (-not $NoNativeBuild) {
    & (Join-Path $PSScriptRoot 'build.ps1') -BuildDir $NativeBuild
}
$projectFile = Join-Path $project 'WinUI/ToneKeep.csproj'
dotnet restore $projectFile --locked-mode
if ($LASTEXITCODE) { throw 'WinUI dependency restore failed.' }
dotnet publish $projectFile -c Release --no-restore -o $Output
if ($LASTEXITCODE) { throw 'WinUI build failed.' }
# The WinUI XAML compiler emits loose XBF files and the app PRI in the build directory.
# Publish does not copy these project resources with every Windows App SDK version.
$compiledUi = Join-Path $project 'WinUI/bin/Release/net8.0-windows10.0.26100.0/win-x64'
$assets = @('App.xbf','MainWindow.xbf','MusicRow.xbf','Theme.xbf','ToneKeep.pri')
foreach ($asset in $assets) {
    Copy-Item -LiteralPath (Join-Path $compiledUi $asset) -Destination $Output -Force
}
Copy-Item -LiteralPath (Join-Path $NativeBuild 'ToneKeepEngine.dll'), (Join-Path $project 'resources/ToneKeep.ico') -Destination $Output -Force
Copy-Item -LiteralPath (Join-Path $project '..\LICENSE'), (Join-Path $project 'README.ja.md'), (Join-Path $project 'README.md'),
    (Join-Path $project 'THIRD_PARTY_NOTICES.md'), (Join-Path $project 'dependencies.lock.json'),
    (Join-Path $project 'dependency-sources.json') -Destination $Output -Force
Copy-Item -LiteralPath (Join-Path $project 'licenses') -Destination $Output -Recurse -Force
if (-not $NoTools) {
    $tools = Join-Path $project 'runtime'
    $destination = Join-Path $Output 'tools'
    New-Item -ItemType Directory -Force $destination | Out-Null
    $manifest = Get-Content -LiteralPath (Join-Path $tools 'SHA256SUMS.json') -Raw | ConvertFrom-Json
    foreach ($entry in $manifest.PSObject.Properties) {
        $file = Join-Path $tools $entry.Name
        if ((Get-FileHash -LiteralPath $file -Algorithm SHA256).Hash.ToLowerInvariant() -ne $entry.Value) {
            throw "Runtime hash mismatch: $($entry.Name)"
        }
        Copy-Item -LiteralPath $file -Destination $destination -Force
    }
    Copy-Item -LiteralPath (Join-Path $tools 'SHA256SUMS.json') -Destination $destination -Force
}
