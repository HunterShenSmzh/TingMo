[CmdletBinding()]
param([switch]$Preview, [string]$GradlePath, [string]$Jdk, [string]$Sdk,
    [string]$Tests, [switch]$Full)
$ErrorActionPreference = 'Stop'
if (@($Preview.IsPresent, $Full.IsPresent, [bool]$Tests).Where({ $_ }).Count -gt 1) {
    throw 'Choose one of -Tests, -Full and -Preview'
}
$location = $PSScriptRoot
$variables = 'JAVA_HOME','ANDROID_HOME','ANDROID_SDK_ROOT','ANDROID_USER_HOME','GRADLE_USER_HOME','GRADLE_OPTS'
$original = @{}
foreach ($k in $variables) { $original[$k]=[Environment]::GetEnvironmentVariable($k,'Process') }
Push-Location -LiteralPath $location
try {
    # Host JVM tests alone accept some expressions that fail during Android class initialization.
    if ($env:OS -eq 'Windows_NT' -and (Get-Command python -ErrorAction SilentlyContinue) -and
        (Test-Path -LiteralPath "$env:SystemRoot\System32\icu.dll")) {
        & python -X utf8 -B "$location\tools\check_android_regex.py"
        if ($LASTEXITCODE) { throw "ICU regex check failed ($LASTEXITCODE)" }
    } else {
        Write-Warning "Skipping the ICU regex check. It needs Python 3 and Windows icu.dll."
    }
    if (!$Jdk) { $Jdk=$env:JAVA_HOME }
    if (!$Jdk) {
        $studio=(Get-ItemProperty -Path 'HKLM:\Software\Android Studio' -ErrorAction SilentlyContinue).Path
        if (!$studio) { $studio=Join-Path $env:ProgramFiles 'Android\Android Studio' }
        $Jdk=Join-Path $studio 'jbr'
    }
    if (!$Sdk) { $Sdk=$env:ANDROID_HOME }
    if (!$Sdk) { $Sdk=Join-Path $env:LOCALAPPDATA 'Android\Sdk' }
    if (!(Test-Path -LiteralPath "$Jdk\bin\java.exe")) { throw "Specify a JDK 21 directory using -Jdk" }
    if (!(Test-Path -LiteralPath "$Sdk\platforms\android-36\android.jar")) { throw "Specify an Android 36 SDK directory using -Sdk" }
    $env:JAVA_HOME=$Jdk
    $env:ANDROID_HOME=$Sdk
    $env:ANDROID_SDK_ROOT=$Sdk
    $env:ANDROID_USER_HOME=Join-Path $location '.local\android'
    $env:GRADLE_USER_HOME=Join-Path $location '.local\gradle'
    $env:GRADLE_OPTS="-Duser.home=`"$location\.local`""
    if ($env:HTTPS_PROXY) {
        $proxy=[uri]$env:HTTPS_PROXY
        if ($proxy.Host -and $proxy.Port -gt 0) {
            $env:GRADLE_OPTS+=" -Dhttps.proxyHost=$($proxy.Host) -Dhttps.proxyPort=$($proxy.Port) -Dhttp.proxyHost=$($proxy.Host) -Dhttp.proxyPort=$($proxy.Port)"
        }
    }
    if (!$GradlePath) { $GradlePath=Join-Path $location 'gradlew.bat' }
    if (!$Full -and !$Preview) {
        $tasks=@(':app:compileDebugKotlin')
        if ($Tests) {
            $tasks=@(':app:testDebugUnitTest')
            foreach ($name in ($Tests -split ',')) {
                $filter=$name.Trim()
                if ($filter -notmatch '^[a-zA-Z0-9_.*]+$' -or $filter -notmatch '[a-zA-Z]') { throw 'Specify test class names separated by commas' }
                $tasks+=@('--tests',$filter)
            }
        }
        & $GradlePath --console=plain --max-workers=1 @tasks
        if ($LASTEXITCODE) { throw "Development check failed ($LASTEXITCODE)" }
        return
    }
    $tasks=@(':app:testDebugUnitTest',':app:lintDebug',':app:packageDebug','--rerun',':app:assembleDebug')
    $variant='debug'
    if ($Preview) {
        $tasks=@(':app:packageRelease','--rerun',':app:assembleRelease','-PpreviewSigning=true')
        $variant='release'
    }
    & $GradlePath --console=plain @tasks
    if ($LASTEXITCODE) { throw "Gradle failed ($LASTEXITCODE)" }
    $apk=Join-Path $location "app\build\outputs\apk\$variant\app-$variant.apk"
    & "$Sdk\build-tools\36.0.0\apksigner.bat" verify --verbose $apk
    if ($LASTEXITCODE) { throw "APK verification failed" }
    Get-FileHash -Algorithm SHA256 -LiteralPath $apk
}
finally {
    Pop-Location
    foreach ($k in $variables) { [Environment]::SetEnvironmentVariable($k,$original[$k],'Process') }
}
