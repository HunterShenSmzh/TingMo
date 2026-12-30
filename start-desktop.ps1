[CmdletBinding()]
param([switch]$Verify, [switch]$Package, [string]$Jdk, [string]$GradlePath, [string]$DataDir)
$ErrorActionPreference = 'Stop'
$root = $PSScriptRoot
$local = Join-Path $root '.local'
$variables = 'JAVA_HOME','GRADLE_USER_HOME','GRADLE_OPTS','JAVA_TOOL_OPTIONS','TEMP','TMP',
    'npm_config_cache','npm_config_maxsockets','npm_config_update_notifier','electron_config_cache',
    'ELECTRON_GET_CACHE_ROOT','NODE_USE_ENV_PROXY'
$original = @{}
foreach ($key in $variables) { $original[$key] = [Environment]::GetEnvironmentVariable($key,'Process') }
if ($DataDir) { $DataDir = $ExecutionContext.SessionState.Path.GetUnresolvedProviderPathFromPSPath($DataDir) }
Push-Location -LiteralPath $root
try {
    if (!$Jdk) { $Jdk = $env:JAVA_HOME }
    if (!$Jdk) {
        $studio = (Get-ItemProperty -Path 'HKLM:\Software\Android Studio' -ErrorAction SilentlyContinue).Path
        if (!$studio) { $studio = Join-Path $env:ProgramFiles 'Android\Android Studio' }
        $Jdk = Join-Path $studio 'jbr'
    }
    if (!(Test-Path -LiteralPath "$Jdk\bin\java.exe")) { throw 'Specify JDK 21 with -Jdk or JAVA_HOME.' }
    $env:JAVA_HOME = (Resolve-Path -LiteralPath $Jdk).Path
    $nodeVersion = & node.exe -p 'process.versions.node'
    if ($LASTEXITCODE -or [version]$nodeVersion -lt [version]'22.12.0') { throw 'Node.js 22.12+ required.' }
    $env:GRADLE_USER_HOME = Join-Path $local 'gradle'
    $env:TEMP = $env:TMP = Join-Path $local 'tmp'
    [void][IO.Directory]::CreateDirectory($env:TEMP)
    $env:JAVA_TOOL_OPTIONS += " -Duser.home=`"$local`" -XX:ActiveProcessorCount=4 -Djava.io.tmpdir=`"$env:TEMP`""
    $env:GRADLE_OPTS += ' -Dorg.gradle.java.installations.auto-detect=false -Dorg.gradle.java.installations.auto-download=false'
    if ($env:HTTPS_PROXY) {
        $proxy = [uri]$env:HTTPS_PROXY
        if ($proxy.Host -and $proxy.Port -gt 0) {
            $env:GRADLE_OPTS += " -Dhttps.proxyHost=$($proxy.Host) -Dhttps.proxyPort=$($proxy.Port) -Dhttp.proxyHost=$($proxy.Host) -Dhttp.proxyPort=$($proxy.Port)"
        }
    }
    if (!$GradlePath) { $GradlePath = Join-Path $root 'gradlew.bat' }
    $tasks = @('studioRuntime')
    if ($Verify) { $tasks += 'test' }
    & $GradlePath -p desktop --no-daemon --console=plain --max-workers=3 @tasks
    if ($LASTEXITCODE) { throw "Desktop build failed ($LASTEXITCODE)" }

    Set-Location -LiteralPath (Join-Path $root 'desktop')
    $env:npm_config_cache = Join-Path $local 'npm'
    $env:npm_config_update_notifier = 'false'
    $env:npm_config_maxsockets = '4'
    $env:electron_config_cache = $env:ELECTRON_GET_CACHE_ROOT = Join-Path $local 'electron-cache'
    $env:NODE_USE_ENV_PROXY = '1'
    if (!(Test-Path -LiteralPath 'node_modules')) {
        & npm.cmd ci --ignore-scripts --no-audit --no-fund
        if ($LASTEXITCODE) { throw "npm ci failed ($LASTEXITCODE)" }
    }
    & npm.cmd ls --depth=0
    if ($LASTEXITCODE) { throw 'Check desktop/node_modules against the lock file before launching.' }
    if ($Verify) {
        foreach ($script in 'check','test','test:bridge','test:ui') {
            & npm.cmd run $script
            if ($LASTEXITCODE) { throw "$script failed ($LASTEXITCODE)" }
        }
    }
    if ($Package) {
        & (Join-Path $root 'desktop\tools\package-win.ps1')
    } elseif (!$Verify) {
        $options = @('.')
        if ($DataDir) { $options += "--data-dir=$DataDir" }
        & node.exe node_modules/electron/cli.js @options
        if ($LASTEXITCODE) { throw "Electron failed ($LASTEXITCODE)" }
    }
} finally {
    Pop-Location
    foreach ($key in $variables) { [Environment]::SetEnvironmentVariable($key,$original[$key],'Process') }
}
