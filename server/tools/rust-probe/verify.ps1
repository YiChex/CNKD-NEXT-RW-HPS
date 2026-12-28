#requires -Version 7.0
[CmdletBinding()]
param(
    [string]$CacheDirectory = "$PSScriptRoot/../../build/check-dependencies",
    [ValidateRange(1,8)][int]$Rounds = 4
)
$ErrorActionPreference = 'Stop'
$tools = Split-Path $PSScriptRoot -Parent
$server = Split-Path $tools -Parent
$cache = (Resolve-Path -LiteralPath $CacheDirectory).Path
$files = foreach ($entry in Import-Csv "$tools/engine-free-dependencies.csv") {
    $file = Join-Path $cache (Split-Path $entry.path -Leaf)
    if ((Get-FileHash -LiteralPath $file).Hash -ne $entry.sha256) { throw "Check compiler dependency $file" }
    $file
}
$sep = [IO.Path]::PathSeparator
$compiler = $files -join $sep
$stdlib = "$cache/kotlin-stdlib-2.0.0.jar"
$src = "$server/Server-Core/src/main/java/net/rwhps/server/analytics/StatisticsVerdict.kt"
$dir = (New-Item -ItemType Directory -Force "$server/build/rust-probe/$([Guid]::NewGuid().ToString('N'))").FullName
$suffix = if ($IsWindows) { '.exe' } else { '' }
$java = if ($env:JAVA_HOME) { "$env:JAVA_HOME/bin/java$suffix" } else { (Get-Command java).Source }
$worker = "$dir/worker$suffix"
$tests = "$dir/tests$suffix"
Push-Location -LiteralPath $dir
try {
    rustc --version
    & $java -version
    # A relative output keeps MinGW ld from re-encoding non-ASCII checkout paths.
    rustc --edition=2021 -Dwarnings --test "$PSScriptRoot/worker.rs" -o "tests$suffix"
    if ($LASTEXITCODE) { throw 'Rust test compilation failed' }
    & $tests
    if ($LASTEXITCODE) { throw 'Rust unit checks failed' }
    rustc --edition=2021 -Dwarnings -O "$PSScriptRoot/worker.rs" -o "worker$suffix"
    if ($LASTEXITCODE) { throw 'Rust compilation failed' }
    & $java '-Dfile.encoding=UTF-8' -cp $compiler org.jetbrains.kotlin.cli.jvm.K2JVMCompiler -jvm-target 11 -no-stdlib -no-reflect -classpath $stdlib -d "$dir/classes" $src "$PSScriptRoot/Probe.kt"
    if ($LASTEXITCODE) { throw 'JVM compilation failed' }
    foreach ($round in 1..$Rounds) {
        Write-Output "round=$round"
        & $java -Xmx256m -cp "$dir/classes$sep$stdlib" probe.ProbeKt $worker $java ($round - 1) | Tee-Object -FilePath "$dir/round-$round.log"
        if ($LASTEXITCODE) { throw "Probe failed at round $round" }
    }
    Write-Output "Probe logs in $dir"
} finally {
    Pop-Location
}
