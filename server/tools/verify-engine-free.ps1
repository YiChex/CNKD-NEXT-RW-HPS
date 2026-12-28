#requires -Version 7.0
<#
Run the plugin tool and engine-independent Kotlin tests from a clean checkout.
Requires JDK 17. The first online run downloads pinned Maven Central artifacts.
#>
[CmdletBinding()]
param(
    [string]$CacheDirectory = "$PSScriptRoot/../build/check-dependencies",
    [switch]$Offline
)
$ErrorActionPreference = 'Stop'
$root = (Resolve-Path "$PSScriptRoot/..").Path
$cache = (New-Item -ItemType Directory -Path $CacheDirectory -Force).FullName
$run = Join-Path $root ("build/engine-free/" + [guid]::NewGuid().ToString('N'))
$classes = (New-Item -ItemType Directory -Path "$run/classes" -Force).FullName
$separator = [IO.Path]::PathSeparator
$java = if ($env:JAVA_HOME) { "$env:JAVA_HOME/bin/java" } else { "java" }
$javac = if ($env:JAVA_HOME) { "$env:JAVA_HOME/bin/javac" } else { "javac" }

function Get-CheckedDependency($item) {
    $artifact = $item.path
    $path = Join-Path $cache (Split-Path -Leaf $artifact)
    if (!(Test-Path -LiteralPath $path)) {
        if ($Offline) { throw "Missing offline dependency $artifact" }
        $part = "$path.$([guid]::NewGuid().ToString('N')).part"
        try {
            Invoke-WebRequest -Uri "https://repo.maven.apache.org/maven2/$artifact" -OutFile $part -MaximumRetryCount 2
            if ((Get-FileHash -LiteralPath $part).Hash -ne $item.sha256) { throw "Bad download for $artifact" }
            Move-Item -LiteralPath $part -Destination $path
        } finally {
            if (Test-Path -LiteralPath $part) { Remove-Item -LiteralPath $part }
        }
    }
    if ((Get-FileHash -LiteralPath $path).Hash -ne $item.sha256) { throw "Check local dependency $path" }
    return $path
}

$dependencies = Import-Csv "$PSScriptRoot/engine-free-dependencies.csv"
$locations = foreach ($item in $dependencies) { Get-CheckedDependency $item }
$compilerCP = $locations -join $separator
$testCP = (@($classes) + @($locations | Where-Object {
    (Split-Path $_ -Leaf) -notmatch 'compiler|daemon|reflect|script-runtime|trove4j'
})) -join $separator

Push-Location $root
try {
    $api = @(Get-ChildItem Server-Plugin-API/src/main -Filter '*.java' -Recurse -File | ForEach-Object FullName)
    $sources = @(Get-ChildItem shared/plugin-version/src/main,Plugin-Tool/src/main,Plugin-Tool/src/test -Filter '*.java' -Recurse -File | ForEach-Object FullName)
    & $javac --release 11 -encoding UTF-8 -d $classes @api
    if ($LASTEXITCODE) { throw 'Plugin API compilation failed' }
    & $javac --release 11 -encoding UTF-8 -classpath $testCP -d $classes @sources
    if ($LASTEXITCODE) { throw 'Plugin tool compilation failed' }

    $main = 'Server-Core/src/main/java/net/rwhps/server'
    $test = 'Server-Core/src/test/java/net/rwhps/server'
    & $javac --release 11 -encoding UTF-8 -d $classes "$main/util/game/command/CommandRegistry.java"
    if ($LASTEXITCODE) { throw 'Command registry compilation failed' }
    $units = @(
        'command/StartModeTriagePolicy',
        'dependent/redirections/game/CooperativeSurvivalVerdictTransformer',
        'analytics/StatisticsBuffer', 'analytics/StatisticsFrames', 'analytics/StatisticsTimings',
        'game/room/RoomOperation', 'game/room/SurvivalHumanRoster', 'plugin/GetVersion', 'plugin/v2/V2PluginExecution', 'util/game/SystemMessageTextSupport',
        'plugin/v2/PluginResourceScope', 'plugin/v2/PluginCommandDispatcher', 'plugin/v2/PluginTaskRegistration',
        'plugin/beta/UpListSnapshotSupport', 'plugin/beta/UpListResponseSupport', 'plugin/beta/UpListRequestThrottle'
    )
    $policies = @(
        'BattleRoomLobbyRecoveryPolicy', 'BattleRoomTransitionPolicy', 'GameOverSettlePolicy',
        'GameSyncSafetyPolicy', 'LatencySampleWindow', 'MapPingMessageWhitelist',
        'OriginalSurrenderPacketProbe', 'StartModeHostAuthorityPolicy', 'StartModeNoNukesPriorityPolicy',
        'StartModePersistentAuthorityPolicy', 'TeamSurrenderVotePolicy', 'SurvivalBuildingCounts', 'EngineQueueDrain',
        'HeartbeatCycle'
    )
    $units += @($policies | ForEach-Object { "plugin/internal/headless/support/$_" })
    $kotlin = foreach ($unit in $units) {
        "$main/$unit.kt"
        "$test/${unit}Test.kt"
    }
    $kotlin += @("$test/util/game/command/CommandRegistryTest.kt")
    $kotlin += @("$main/plugin/internal/headless/support/GameQueueMetrics.kt")
    $kotlin += @("$main/plugin/PluginRuntimeMetrics.kt", "$main/plugin/v2/PluginLogSink.kt")
    $kotlin += @(Get-ChildItem ASM-Framework/src/main/kotlin,ASM-Framework/src/test/kotlin -Filter '*.kt' -Recurse -File | ForEach-Object FullName)
    $kotlin += @("$main/analytics/StatisticsRecordSize.kt", "$main/analytics/StatisticsVerdict.kt", "$test/analytics/StatisticsPolicyTest.kt")
    # The fixtures are outside Gradle source sets and never ship in a host JAR.
    $kotlin += @("$main/analytics/StatisticsBridge.kt", "$test/analytics/StatisticsRecordTest.kt")
    $kotlin += @(Get-ChildItem tools/statistics-fixtures -File -Filter '*.kt' | ForEach-Object FullName)
    & $java '-Dfile.encoding=UTF-8' -cp $compilerCP org.jetbrains.kotlin.cli.jvm.K2JVMCompiler -no-reflect -no-stdlib -jvm-target 11 -classpath $testCP -d $classes @kotlin
    if ($LASTEXITCODE) { throw 'Kotlin policy compilation failed' }

    & $java '-Dfile.encoding=UTF-8' -cp $testCP org.junit.platform.console.ConsoleLauncher execute "--scan-class-path=$classes" --fail-if-no-tests --disable-ansi-colors --disable-banner --details=summary --reports-dir "$run/results"
    if ($LASTEXITCODE) { throw "Regression tests failed. Reports in $run/results" }
    Write-Output "Engine-independent checks passed. Reports in $run/results"
} finally {
    Pop-Location
}
