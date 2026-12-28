#requires -Version 7.0
# Run from any directory with JAVA_HOME and ANDROID_HOME set. Use -Offline with a populated Gradle cache.
param([switch]$Offline)

$ErrorActionPreference = 'Stop'
$wrapper = if ($IsWindows) { './gradlew.bat' } else { './gradlew' }
$tool = if ($IsWindows) { 'lint.bat' } else { 'lint' }
$lint = (Get-Item -LiteralPath (Join-Path $env:ANDROID_HOME "cmdline-tools/latest/bin/$tool")).FullName
$checks = 'AuthLeak,SecureRandom,GetInstance,TrulyRandom,TrustAllX509TrustManager,CustomX509TrustManager'
$package = 'cool.hin.memox.data.agent'
$path = $package.Replace('.', '/')

Push-Location -LiteralPath (Split-Path -Parent $PSScriptRoot)
try {
    $gradleArgs = @(':app:testDebugUnitTest', '--tests', "$package.AgentApi*Test")
    if ($Offline) { $gradleArgs += '--offline' }
    & $wrapper @gradleArgs
    if ($LASTEXITCODE -ne 0) { throw 'Agent API regression tests failed' }

    # Fail closed if a test filter, disabled task or skipped test omits authentication coverage.
    $results = 'app/build/test-results/testDebugUnitTest'
    foreach ($name in 'AgentApiSyncSecurityTest', 'AgentApiHttpTest') {
        $suite = ([xml](Get-Content -LiteralPath "$results/TEST-$package.$name.xml" -Raw)).testsuite
        if ([int]$suite.tests -lt 1 -or [int]$suite.skipped -or [int]$suite.errors -or [int]$suite.failures) {
            throw "Incomplete security regression suite: $name"
        }
        Write-Output "$name passed ($($suite.tests) tests)"
    }

    # Give standalone lint the merged minSdk and just the Agent API sources and bytecode.
    $build = (Resolve-Path -LiteralPath 'app/build').Path
    $report = Join-Path $build 'agent-api-security.sarif'
    $stage = New-Item -ItemType Directory -Path (Join-Path ([IO.Path]::GetTempPath()) "memox-lint-$([guid]::NewGuid())")
    try {
        $src = New-Item -ItemType Directory -Path "$stage/src/$path" -Force
        $bin = New-Item -ItemType Directory -Path "$stage/bin/classes/$path" -Force
        Copy-Item -LiteralPath "$build/intermediates/merged_manifests/debug/processDebugManifest/AndroidManifest.xml" -Destination $stage
        Copy-Item -Path "app/src/main/java/$path/*.kt" -Destination $src
        Copy-Item -Path "$build/tmp/kotlin-classes/debug/$path/*.class" -Destination $bin
        if (!(Test-Path -LiteralPath "$src/AgentApiServer.kt") -or !(Test-Path -LiteralPath "$bin/AgentApiServer.class")) {
            throw 'Missing Agent API sources or debug bytecode'
        }
        Set-Content -LiteralPath "$stage/project.properties" -Value 'target=android-36'
        & $lint --offline --exitcode --check $checks --error $checks --sarif $report --text stdout $stage.FullName
        if ($LASTEXITCODE -ne 0) { throw "Agent API lint failed. See $report" }
    } finally {
        Remove-Item -LiteralPath $stage.FullName -Recurse -Force
    }
} finally {
    Pop-Location
}
