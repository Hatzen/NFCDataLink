---
name: verify-workspace
description: >-
  Use this skill to run the full verification pipeline for NFCDataLink, including
  unit tests, protocol simulations, Android Lint, library AAR packaging, and
  Play Store R8 release APK assembly.
---

# Verify Workspace Skill

Run this workflow whenever you add or modify code in `:nfc-datalink` or `:app` to ensure 100% compilation, test pass rate, lint cleanliness, and Play Store release readiness.

## Steps

1. Execute the automated verification script:
   [verify.ps1](./scripts/verify.ps1)
2. If any unit test fails, inspect the report at:
   - `nfc-datalink/build/reports/tests/testDebugUnitTest/index.html`
   - `app/build/reports/tests/testDebugUnitTest/index.html`
3. If Android Lint reports errors, inspect:
   - `nfc-datalink/build/reports/lint-results-debug.txt`
   - `app/build/reports/lint-results-debug.txt`

