param([string]$Studio="C:\Program Files\Android\Android Studio")
$ErrorActionPreference="Stop"
Set-Location $PSScriptRoot
$kot="$Studio\plugins\Kotlin\kotlinc"
$java="$Studio\jbr\bin\java.exe"
[void][System.IO.Directory]::CreateDirectory("$PSScriptRoot\build")
& $java -cp "$kot\lib\*" org.jetbrains.kotlin.cli.jvm.K2JVMCompiler -kotlin-home $kot -d build\tests.jar app\src\main\java\dev\quietfeed\Rules.kt app\src\main\java\dev\quietfeed\AccessRules.kt test\RulesTest.kt
if ($LASTEXITCODE) { throw "Compile failed" }
& $java -cp "build\tests.jar;$kot\lib\kotlin-stdlib.jar" dev.quietfeed.RulesTestKt
if ($LASTEXITCODE) { throw "Test failed" }