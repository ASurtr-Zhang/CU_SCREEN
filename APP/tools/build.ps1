param(
    [Parameter(ValueFromRemainingArguments = $true)]
    [string[]]$GradleArgs
)

# Windows + non-ASCII checkout paths: AGP's AIDL compiler can fail on Unicode
# project paths. Build through a temporary ASCII drive letter when needed.
$repo = Split-Path -Parent $PSScriptRoot
$nonAscii = $repo -match '[^\x00-\x7F]'
$drive = $null
$useSubst = $false

if ($nonAscii) {
    foreach ($letter in @('X:', 'Y:', 'Z:', 'W:', 'V:')) {
        if (-not (Test-Path ($letter + '\'))) {
            $drive = $letter
            break
        }
    }
    if (-not $drive) {
        Write-Error 'No free drive letter for a temporary ASCII mapping. Move the repository to an ASCII path or free a drive letter first.'
        exit 1
    }
    cmd /c "subst $drive `"$repo`""
    if ($LASTEXITCODE -ne 0) {
        Write-Error "subst $drive failed"
        exit 1
    }
    $useSubst = $true
    $buildRoot = $drive + '\'
} else {
    $buildRoot = $repo
}

try {
    Push-Location $buildRoot
    & ($buildRoot + '\gradlew.bat') `
        --no-daemon --max-workers=1 `
        "-Dorg.gradle.jvmargs=-Xmx2048m -XX:MaxMetaspaceSize=512m -XX:ReservedCodeCacheSize=128m -XX:+UseSerialGC" `
        "-Dkotlin.compiler.execution.strategy=in-process" `
        @GradleArgs
    $rc = $LASTEXITCODE
} finally {
    Pop-Location
    if ($useSubst) { cmd /c "subst $drive /d" | Out-Null }
}
exit $rc
