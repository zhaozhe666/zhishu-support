param([switch]$SkipCompile)
$ErrorActionPreference = 'Stop'
$repository = [IO.Path]::GetFullPath((Join-Path $PSScriptRoot '../..'))
Set-Location -LiteralPath $repository
if (-not $SkipCompile) {
    & ./mvnw.cmd '-DskipTests' 'test-compile' 'dependency:build-classpath' '-Dmdep.includeScope=test' '-Dmdep.outputFile=target/step5-browser-classpath.txt'
    if ($LASTEXITCODE -ne 0) { throw 'HTTPS browser fixture compilation failed.' }
}
$dependencies = (Get-Content -LiteralPath 'target/step5-browser-classpath.txt' -Raw).Trim()
$classpath = (Join-Path $repository 'target/test-classes') + ';' + (Join-Path $repository 'target/classes') + ';' + $dependencies
& java '-Dspring.profiles.active=test' '-Dauth.browser.origin=https://localhost:5443' `
    '-Dauth.browser.secureCookie=true' '-Dauth.browser.cookieName=__Host-zhishu_refresh' `
    '-Dauth.browser.expirationMinutes=480' '-Dauth.browser.extraUsers=true' `
    '-Dauth.browser.artifact=target/step5/fixture.json' '-cp' $classpath `
    'com.zhishu.support.auth.AuthBrowserAcceptanceServer'
exit $LASTEXITCODE
