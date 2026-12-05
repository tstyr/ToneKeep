param([string]$Configuration = 'Release', [switch]$Package, [string]$BuildDir)
$ErrorActionPreference = 'Stop'
$projectRoot = Split-Path $PSScriptRoot -Parent
if (-not $BuildDir) { $BuildDir = Join-Path $projectRoot 'out/msvc' }
$vswhere = "${env:ProgramFiles(x86)}/Microsoft Visual Studio/Installer/vswhere.exe"
if ($env:TONEKEEP_MSVC) {
    $sdkRoot = if ($env:TONEKEEP_SDK) { $env:TONEKEEP_SDK } else { "${env:ProgramFiles(x86)}/Windows Kits/10" }
    $sdkVersion = (Get-ChildItem "$sdkRoot/Lib" -Directory | Sort-Object Name -Descending | Select-Object -First 1).Name
    $env:PATH = "$env:TONEKEEP_MSVC/bin/Hostx64/x64;$sdkRoot/bin/$sdkVersion/x64;$env:PATH"
    $env:INCLUDE = "$env:TONEKEEP_MSVC/include;$sdkRoot/Include/$sdkVersion/ucrt;$sdkRoot/Include/$sdkVersion/um;$sdkRoot/Include/$sdkVersion/shared;$sdkRoot/Include/$sdkVersion/winrt;$sdkRoot/Include/$sdkVersion/cppwinrt"
    $env:LIB = "$env:TONEKEEP_MSVC/lib/x64;$sdkRoot/Lib/$sdkVersion/ucrt/x64;$sdkRoot/Lib/$sdkVersion/um/x64"
} else {
    $vsInstall = & $vswhere -latest -prerelease -products '*' -property installationPath
    if (-not $vsInstall) { throw 'MSVC Build Tools with the Windows SDK is required.' }
    $devCmd = Join-Path $vsInstall 'Common7/Tools/VsDevCmd.bat'
    $environment = & $env:ComSpec /d /c "call `"$devCmd`" -arch=x64 -host_arch=x64 >nul && set"
    if ($LASTEXITCODE) { throw 'Cannot initialize MSVC.' }
    foreach ($line in $environment) { if ($line -match '^([^=]+)=(.*)$') { [Environment]::SetEnvironmentVariable($matches[1], $matches[2], 'Process') } }
}
cmake -S $projectRoot -B $BuildDir -G 'NMake Makefiles' "-DCMAKE_BUILD_TYPE=$Configuration"
if ($LASTEXITCODE) { throw 'CMake configuration failed.' }
cmake --build $BuildDir
if ($LASTEXITCODE) { throw 'Compilation failed.' }
ctest --test-dir $BuildDir --output-on-failure
if ($LASTEXITCODE) { throw 'Tests failed.' }
if ($Package) {
    & (Join-Path $PSScriptRoot "build-winui.ps1") -NativeBuild $BuildDir -NoNativeBuild
    & (Join-Path $PSScriptRoot "package.ps1") -WinUI
}
