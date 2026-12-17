#!/usr/bin/env bash
# Run Gradle, tee output to a log file, and on failure re-emit the key
# error lines as a GitHub Actions ::error:: annotation.
#
# Why: job logs require repo-admin access to download, but annotations
# are readable through the public API. Without this, a failing CI run
# only reports "Process completed with exit code 1" and the actual
# Gradle error is invisible to anyone without admin rights.
#
# Usage: run-gradle.sh <log-file> <gradle-args...>
set -uo pipefail

log_file="$1"
shift

./gradlew "$@" --console=plain --stacktrace 2>&1 | tee "$log_file"
status=${PIPESTATUS[0]}

if [ "$status" -ne 0 ]; then
    # Pull the interesting part of the failure: Gradle's
    # "What went wrong" block, compiler/CMake errors, stack causes.
    excerpt=$(grep -B2 -A8 -E 'What went wrong|FAILURE:|error:|Caused by|Exception' "$log_file" | head -n 50)
    if [ -z "$excerpt" ]; then
        excerpt=$(tail -n 50 "$log_file")
    fi
    # Cap the size (annotations have length limits), then escape for
    # the workflow-command format: % -> %25, CR -> %0D, LF -> %0A.
    excerpt=$(printf '%s' "$excerpt" | head -c 6000)
    excerpt=${excerpt//%/%25}
    excerpt=${excerpt//$'\r'/%0D}
    excerpt=${excerpt//$'\n'/%0A}
    echo "::error::Gradle failed (exit $status), log excerpt:%0A$excerpt"
fi

exit "$status"
