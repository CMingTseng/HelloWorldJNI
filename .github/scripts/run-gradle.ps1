# Windows equivalent of run-gradle.sh: run Gradle, tee output to a log
# file, and on failure re-emit the key error lines as a GitHub Actions
# ::error:: annotation (readable via the public annotations API, unlike
# job logs which need repo-admin access).
#
# Usage: run-gradle.ps1 <log-file> <gradle-args...>
param(
    [Parameter(Mandatory = $true)][string]$LogFile,
    [Parameter(ValueFromRemainingArguments = $true)][string[]]$GradleArgs
)

& .\gradlew.bat @GradleArgs --console=plain --stacktrace 2>&1 |
    Tee-Object -FilePath $LogFile
$status = $LASTEXITCODE

if ($status -ne 0) {
    $lines = Get-Content $LogFile
    $excerptLines = $lines | Select-String -Pattern 'What went wrong|FAILURE:|error:|Caused by|Exception' -Context 2, 8 |
        ForEach-Object { $_.Context.PreContext + $_.Line + $_.Context.PostContext } |
        Select-Object -First 50
    if (-not $excerptLines) {
        $excerptLines = $lines | Select-Object -Last 50
    }
    $excerpt = ($excerptLines -join "`n")
    if ($excerpt.Length -gt 6000) { $excerpt = $excerpt.Substring(0, 6000) }
    # Escape for the workflow-command format: % -> %25, CR -> %0D, LF -> %0A.
    $excerpt = $excerpt.Replace('%', '%25').Replace("`r", '%0D').Replace("`n", '%0A')
    Write-Output "::error::Gradle failed (exit $status), log excerpt:%0A$excerpt"
}

exit $status
