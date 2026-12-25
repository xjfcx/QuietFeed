param(
    [string]$Sdk="$env:USERPROFILE\AppData\Local\Android\Sdk",
    [string]$Studio="C:\Program Files\Android\Android Studio",
    [string]$Platform="android-37.0",
    [string]$Tools="36.0.0"
)
$ErrorActionPreference = "Stop"
Set-Location $PSScriptRoot
$env:JAVA_HOME = Join-Path $Studio "jbr"
$env:Path = "$env:JAVA_HOME\bin;$env:Path"
$bt = Join-Path $Sdk "build-tools\$Tools"
$android = Join-Path $Sdk "platforms\$Platform\android.jar"
$kot = Join-Path $Studio "plugins\Kotlin\kotlinc"
$stdlib = "$kot\lib\kotlin-stdlib.jar"
$base = "app\src\main"
$work = Join-Path $PSScriptRoot ("build\"+[guid]::NewGuid().ToString('N').Substring(0,8))
$classes = "$work\stubs"
[void][System.IO.Directory]::CreateDirectory($classes)
function Invoke-BuildTool {
    param([string]$Program, [string[]]$Arguments)
    & $Program @Arguments
    if ($LASTEXITCODE -ne 0) { throw "Build failed ($LASTEXITCODE) in $Program" }
}
$source = @(Get-ChildItem api-stubs\src -Recurse -Filter *.java | ForEach-Object {$_.FullName})
Invoke-BuildTool javac (@('--release','8','-Xlint:-options','-encoding','UTF-8','-d',$classes)+$source)
Invoke-BuildTool jar @("-J-Djava.io.tmpdir=$work",'cf',"$work\api.jar",'-C',$classes,'.')
$kts = @(Get-ChildItem "$base\java" -Recurse -Filter *.kt | ForEach-Object {$_.FullName})
Invoke-BuildTool java (@('-cp',"$kot\lib\*",'org.jetbrains.kotlin.cli.jvm.K2JVMCompiler','-kotlin-home',$kot,'-jvm-target','1.8','-classpath',"$android;$work\api.jar",'-d',"$work\app.jar")+$kts)
Invoke-BuildTool "$bt\aapt2.exe" @('compile','--dir',"$base\res",'-o',"$work\resources.zip")
$xml = [IO.File]::ReadAllText("$PSScriptRoot\$base\AndroidManifest.xml").Replace('<manifest ', '<manifest package="dev.quietfeed" ')
[IO.File]::WriteAllText("$work\AndroidManifest.xml",$xml)
Invoke-BuildTool "$bt\aapt2.exe" @('link','--manifest',"$work\AndroidManifest.xml",'-I',$android,'--min-sdk-version','26','--target-sdk-version','36','--version-code','7','--version-name','1.0','-A',"$base\assets",'-o',"$work\base.apk","$work\resources.zip")
Invoke-BuildTool java @('-cp',"$Studio\plugins\android\lib\r8.jar",'com.android.tools.r8.D8','--release','--min-api','26','--lib',$android,'--classpath',"$work\api.jar",'--output',$work,"$work\app.jar",$stdlib)
Add-Type -AssemblyName System.IO.Compression.FileSystem
$zip=[IO.Compression.ZipFile]::Open("$work\base.apk",'Update')
try { [void][IO.Compression.ZipFileExtensions]::CreateEntryFromFile($zip,"$work\classes.dex",'classes.dex') }
finally { $zip.Dispose() }
Invoke-BuildTool "$bt\zipalign.exe" @('-f','4',"$work\base.apk","$work\aligned.apk")
$key = "$PSScriptRoot\build\local-test.p12"
if (!(Test-Path -LiteralPath $key)) {
    Invoke-BuildTool keytool @('-genkeypair','-alias','localtest','-keystore',$key,'-storepass','android','-keypass','android','-keyalg','RSA','-keysize','3072','-validity','3650','-dname','CN=QuietFeed Test')
}
$apk = "$PSScriptRoot\build\QuietFeed-1.0.apk"
Invoke-BuildTool java @('-jar',"$bt\lib\apksigner.jar",'sign','--ks',$key,'--ks-pass','pass:android','--out',$apk,"$work\aligned.apk")
Invoke-BuildTool java @('-jar',"$bt\lib\apksigner.jar",'verify','--verbose',$apk)
Invoke-BuildTool "$bt\zipalign.exe" @('-c','4',$apk)
Write-Output $apk