$ErrorActionPreference = 'Stop'
$repoRoot = (Resolve-Path (Join-Path $PSScriptRoot '../..')).Path
$buildDir = Join-Path $repoRoot 'work/box-manager-build'
New-Item -ItemType Directory -Force -Path $buildDir | Out-Null
$sdkRoot = if ($env:ANDROID_HOME) { $env:ANDROID_HOME } else { Join-Path $env:LOCALAPPDATA 'Android/Sdk' }
$androidJar = Join-Path $sdkRoot 'platforms/android-36/android.jar'
$d8Path = Join-Path $sdkRoot 'build-tools/36.1.0/d8.bat'
$yaml = Join-Path $buildDir 'snakeyaml-engine-2.10.jar'
if (!(Test-Path -LiteralPath $yaml)) {
    Invoke-WebRequest -Uri 'https://repo.maven.apache.org/maven2/org/snakeyaml/snakeyaml-engine/2.10/snakeyaml-engine-2.10.jar' -OutFile "$yaml.tmp"
    Move-Item -LiteralPath "$yaml.tmp" -Destination $yaml
}
$sources = @('BoxManager.java','BoxDaemon.java','BoxActivation.java','BoxUpgrade.java','SubscriptionName.java') | ForEach-Object { Join-Path $PSScriptRoot $_ }
& javac --release 8 -encoding UTF-8 -classpath "$androidJar;$yaml" -d $buildDir @sources
if ($LASTEXITCODE -ne 0) { throw 'Java compilation failed' }
$classFiles = foreach ($source in $sources) {
    $name = [IO.Path]::GetFileNameWithoutExtension($source)
    (Get-Item -LiteralPath (Join-Path $buildDir "$name.class")).FullName
    Get-ChildItem -LiteralPath $buildDir -Filter ($name + '$*.class') | ForEach-Object FullName
}
& $d8Path --min-api 26 --lib $androidJar --output $buildDir @classFiles $yaml
if ($LASTEXITCODE -ne 0) { throw 'DEX compilation failed' }
Copy-Item -LiteralPath (Join-Path $buildDir 'classes.dex') -Destination (Join-Path $repoRoot 'box/tools/box-manager.dex')
