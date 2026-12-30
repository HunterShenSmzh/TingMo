# Build the desktop ZIP in a fresh private staging directory. Invoke through
# start-desktop.ps1 -Package so Gradle has just synced the JVM classpath.
$ErrorActionPreference = 'Stop'
if ($env:OS -ne 'Windows_NT' -or [Runtime.InteropServices.RuntimeInformation]::OSArchitecture -ne 'X64') {
    throw 'Run this target on Windows x64.'
}
$desktop = Split-Path -Parent $PSScriptRoot
$root = Split-Path -Parent $desktop
$version = (Get-Content -Raw -LiteralPath "$desktop\package.json" -Encoding UTF8 | ConvertFrom-Json).version
if ($version -notmatch '^\d+\.\d+\.\d+$') { throw 'Expected a numeric desktop version.' }
$label = "TingMo-$version-win-x64"
$build = Join-Path $desktop 'build'
$job = Join-Path $build ("package-" + [guid]::NewGuid().ToString('N').Substring(0, 10))
$stage = Join-Path $job $label
$release = Join-Path $build 'release'
$runtime = 'OpenJDK21U-jre_x64_windows_hotspot_21.0.13.1_2.zip'
$sha = 'e15ee1e54a5a3b38027a09cedfa87bc3348d7dd3ce50866dd3d9671d7fffc6c1'
$cache = Join-Path $root ".local\$runtime"
$source = "https://github.com/adoptium/temurin21-binaries/releases/download/jdk-21.0.13.1%2B2/$runtime"
[void][IO.Directory]::CreateDirectory($job)
if (!(Test-Path -LiteralPath $cache -PathType Leaf)) {
    $part = Join-Path $job 'runtime.zip'
    $ProgressPreference = 'SilentlyContinue'
    Invoke-WebRequest -Uri $source -UseBasicParsing -OutFile $part -TimeoutSec 180
    if ((Get-FileHash -Algorithm SHA256 -LiteralPath $part).Hash -ne $sha) { throw 'Invalid runtime download.' }
    [IO.File]::Copy($part, $cache)
}
if ((Get-FileHash -Algorithm SHA256 -LiteralPath $cache).Hash -ne $sha) {
    throw 'Temurin checksum mismatch. Check the cached JRE before packaging.'
}
& node.exe "$PSScriptRoot\package-win.mjs" $stage
if ($LASTEXITCODE) { throw 'Could not assemble the Electron application.' }

Add-Type -AssemblyName System.IO.Compression.FileSystem
[IO.Compression.ZipFile]::ExtractToDirectory($cache, $job)
$jre = Join-Path $job 'jdk-21.0.13.1+2-jre'
$destination = Join-Path $stage 'resources\jre'
foreach ($path in $jre,$destination) {
    if (![IO.Path]::GetFullPath($path).StartsWith("$job\", [StringComparison]::OrdinalIgnoreCase)) {
        throw 'Unexpected runtime location.'
    }
}
[IO.Directory]::Move($jre, $destination)
$zip = Join-Path $job "$label.zip"
[IO.Compression.ZipFile]::CreateFromDirectory($stage, $zip, [IO.Compression.CompressionLevel]::Optimal, $true, [Text.Encoding]::UTF8)
$check = Join-Path $job 'zip check'
[IO.Compression.ZipFile]::ExtractToDirectory($zip, $check)
& node.exe "$desktop\tests\package-win.e2e.mjs" (Join-Path $check $label)
if ($LASTEXITCODE) { throw 'The extracted application failed its offline smoke test.' }

# Keep previous archives intact, even when rebuilding the same development version.
if (Test-Path -LiteralPath (Join-Path $release "$label.zip")) {
    $release = Join-Path $release (Split-Path -Leaf $job)
}
[void][IO.Directory]::CreateDirectory($release)
$out = Join-Path $release "$label.zip"
[IO.File]::Copy($zip, $out)
$hash = (Get-FileHash -Algorithm SHA256 -LiteralPath $out).Hash.ToLowerInvariant()
[IO.File]::WriteAllText("$out.sha256", "$hash  $label.zip" + [Environment]::NewLine, [Text.Encoding]::ASCII)
Write-Output "Package: $out"
Write-Output "SHA256: $hash"
