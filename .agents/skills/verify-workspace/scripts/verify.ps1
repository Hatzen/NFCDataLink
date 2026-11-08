$ErrorActionPreference = "Stop"
Write-Host "=== Running Full NFCDataLink Verification Suite (Unit Tests, Lint, AAR & Release/Debug APKs) ===" -ForegroundColor Cyan
cmd /c "gradlew.bat testDebugUnitTest lintDebug :nfc-datalink:assembleRelease :app:assembleDebug :app:assembleRelease --no-daemon --console=plain --stacktrace < NUL"
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }

Write-Host "=== ALL VERIFICATION CHECKS PASSED ===" -ForegroundColor Green
