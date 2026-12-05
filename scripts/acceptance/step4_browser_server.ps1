param([switch]$SkipCompile)
$ErrorActionPreference = 'Stop'
$repository = [IO.Path]::GetFullPath((Join-Path $PSScriptRoot '../..'))
Set-Location -LiteralPath $repository
if (-not $SkipCompile) {
    & ./mvnw.cmd '-DskipTests' 'test-compile' 'dependency:build-classpath' '-Dmdep.includeScope=test' '-Dmdep.outputFile=target/step4-browser-classpath.txt'
    if ($LASTEXITCODE -ne 0) { throw 'Browser fixture compilation failed.' }
}
$dependencies = (Get-Content -LiteralPath 'target/step4-browser-classpath.txt' -Raw).Trim()
$classpath = (Join-Path $repository 'target/test-classes') + ';' + (Join-Path $repository 'target/classes') + ';' + $dependencies
& java '-Dspring.profiles.active=test' '-cp' $classpath 'com.zhishu.support.auth.AuthBrowserAcceptanceServer'
exit $LASTEXITCODE
