#requires -Version 7.0
param([Parameter(Mandatory)][string]$Repository, [Parameter(Mandatory)][string]$JournalJava, [string]$CacheDirectory)
$ErrorActionPreference='Stop'
$server=(Resolve-Path (Join-Path $Repository server)).Path
if (!$CacheDirectory) { $CacheDirectory="$server/build/check-dependencies" }
$cache = (Resolve-Path $CacheDirectory).Path
$files=foreach($entry in Import-Csv "$server/tools/engine-free-dependencies.csv"){
    $path=Join-Path $cache (Split-Path $entry.path -Leaf)
    if ((Get-FileHash $path).Hash -ne $entry.sha256){throw "Invalid $path"}
    $path
}
$journal = (Resolve-Path -LiteralPath $JournalJava).Path
if ((Get-FileHash $journal).Hash -ne '79452bf8e808f1e6f24af9d1d6040ab230a6fadb37932995563666c25bb251b5') {throw 'Expected unmodified Journal.java from the linked research snapshot (LF)'}
$out=(New-Item -ItemType Directory -Force "$server/build/journal-study/$([guid]::NewGuid().ToString('N'))").FullName
$java=if ($env:JAVA_HOME) { "$env:JAVA_HOME/bin/java" } else { 'java' }
$javac=if ($env:JAVA_HOME) { "$env:JAVA_HOME/bin/javac" } else { 'javac' }
$sep=[IO.Path]::PathSeparator
$compiler=$files -join $sep
$cp=@("$out/classes","$cache/kotlin-stdlib-2.0.0.jar","$cache/gson-2.10.jar") -join $sep
$src="$server/Server-Core/src/main/java/net/rwhps/server/analytics"
& $javac --release 17 -encoding UTF-8 -d "$out/classes" -cp "$cache/gson-2.10.jar" "$server/Server-Plugin-API/src/main/java/net/rwhps/server/plugin/api/StatisticsRecord.java" $journal
if($LASTEXITCODE){throw 'Java compilation failed'}
& $java -cp $compiler org.jetbrains.kotlin.cli.jvm.K2JVMCompiler -jvm-target 17 -no-stdlib -no-reflect -classpath $cp -d "$out/classes" "$src/StatisticsFrames.kt" "$src/StatisticsRecordSize.kt" "$src/StatisticsVerdict.kt" "$src/StatisticsBuffer.kt" "$PSScriptRoot/JournalProbe.kt"
if($LASTEXITCODE){throw 'Kotlin compilation failed'}
& $java -cp $cp probe.JournalProbeKt $out
if($LASTEXITCODE){throw 'Journal test failed'}
