# THIS HAS NEVER RUN, and not even been parsed: it was written on Linux, without PowerShell. The package isn't signed.
# It needs Windows on x64, a JDK 25 with jpackage in JAVA_HOME, and the WiX Toolset on the PATH, which jpackage uses to
# make the package. See "Packaging Tool User's Guide" by Oracle for the versions of WiX. The first time, it needs access
# to the network, for what the build needs.
#
# Builds an installer (.msi) of the desktop app for Windows. It installs for one user, without administrator rights, and
# makes an entry in the Start menu.
#
# It should install to %LOCALAPPDATA%\Programs\passkmp, which hasn't been tried either. Never to %LOCALAPPDATA%\passkmp,
# where jpackage would put it without --install-dir: the app keeps the store's clone and the settings there, and removing
# or replacing the program must not touch those.
#
# Usage: powershell -ExecutionPolicy Bypass -File scripts\package-windows.ps1 <output directory>
#
# The directory gets passkmp-<version>.msi, with the version in packaging\version. The app has the icon that jpackage
# gives it. There is no passkmp command for Windows: passkmp.exe is the app, and takes the same arguments.
#
# The app has the licences of what it contains, in licences.json, which scripts/licences.py makes. packaging/copyright
# is only in the Debian package.

param(
    [Parameter(Mandatory = $true)]
    [ValidateNotNullOrEmpty()]
    [string] $OutputDirectory
)

Set-StrictMode -Version 2
$ErrorActionPreference = 'Stop'

# PowerShell goes on after a program that failed.
function Assert-Success([string] $What) {
    if ($LASTEXITCODE -ne 0) { throw "$What failed with exit code $LASTEXITCODE" }
}

$root = Split-Path -Parent $PSScriptRoot
$version = (Get-Content -Raw (Join-Path $root 'packaging\version')).Trim()
if ($version -notmatch '^\d+\.\d+\.\d+$') { throw "packaging\version isn't like 1.2.3: $version" }

if (-not $env:JAVA_HOME) { throw 'Set JAVA_HOME to a JDK 25' }
$jpackage = Join-Path $env:JAVA_HOME 'bin\jpackage.exe'
$jarTool = Join-Path $env:JAVA_HOME 'bin\jar.exe'
$release = Join-Path $env:JAVA_HOME 'release'
if (-not ((Test-Path $jpackage) -and (Test-Path $release) -and
        (Select-String -Quiet -Path $release -Pattern '^JAVA_VERSION="25[".]'))) {
    throw "JAVA_HOME isn't a JDK 25 with jpackage: $env:JAVA_HOME"
}

New-Item -ItemType Directory -Force $OutputDirectory | Out-Null
$output = (Resolve-Path $OutputDirectory).Path

Push-Location $root
try {
    & .\kotlin.bat package -m desktopApp -f executable-jar
    Assert-Success 'The build'
} finally {
    Pop-Location
}
$jar = Join-Path $root 'build\tasks\_desktopApp_executableJarJvm\desktopApp-jvm-executable.jar'
if (-not (Test-Path $jar)) { throw "The build didn't make $jar" }

$work = Join-Path $root "build\package-windows.$([guid]::NewGuid())"
New-Item -ItemType Directory $work, "$work\unpacked", "$work\msi" | Out-Null
try {
    # Only the libraries, which are all of the app. scripts/build-image.sh says why.
    Push-Location "$work\unpacked"
    try {
        & $jarTool --extract --file $jar BOOT-INF/lib
        Assert-Success 'Unpacking the jar'
    } finally {
        Pop-Location
    }

    # scripts/build-image.sh has the same modules and options: change them together.
    $modules = 'java.base,java.desktop,java.smartcardio,java.naming,java.logging,java.management,java.xml,java.rmi,' +
        'jdk.unsupported,jdk.crypto.ec,jdk.security.auth'
    $arguments = @(
        '--type', 'msi', '--name', 'passkmp', '--app-version', $version,
        '--description', 'Password manager for pass stores, with the key on a YubiKey',
        '--input', "$work\unpacked\BOOT-INF\lib",
        '--main-jar', 'desktopApp-jvm.jar', '--main-class', 'no.rosbach.pass.MainKt',
        '--dest', "$work\msi", '--temp', "$work\temp",
        '--add-modules', $modules, '--java-options', '--enable-native-access=ALL-UNNAMED',
        # On Windows, --install-dir is relative, by "The jpackage Command" for JDK 25. For one user, that is to
        # %LOCALAPPDATA%: "Basic Packaging" in the Packaging Tool User's Guide for JDK 25 has the default there, and says
        # that this option names the directory. WixAppImageFragmentBuilder.java in JDK 25 puts the two together.
        # https://docs.oracle.com/en/java/javase/25/docs/specs/man/jpackage.html
        # https://docs.oracle.com/en/java/javase/25/jpackage/basic-packaging.html
        '--win-per-user-install', '--install-dir', 'Programs\passkmp', '--win-menu',
        # Never change it: Windows knows by this that a newer package replaces an older one.
        '--win-upgrade-uuid', '2fdbecc4-a0e3-4be3-a789-3da3c51232ee'
    )
    & $jpackage @arguments
    Assert-Success 'jpackage'

    $msi = "passkmp-$version.msi"
    Move-Item -Force "$work\msi\$msi" (Join-Path $output $msi)
    Write-Output "Made $(Join-Path $output $msi)"
} finally {
    Remove-Item -Recurse -Force $work
}
