---
name: simulate-nfc-transfer
description: >-
  Use this skill when testing or debugging NFC transfer edge cases, including
  gigabyte-scale streaming, Reed-Solomon FEC byte corruption repair, compression,
  handshake filtering, and mid-transfer TagLostException disconnects/reconnects.
---

# Simulate NFC Transfer Skill

Because physical NFC hardware requires two Android devices in proximity, `:nfc-datalink` provides `VirtualApduLink` and `FaultInjectingApduTransceiver` to simulate full ISO-DEP <-> HostApduService transfers deterministically on the JVM.

## Steps

1. Use `VirtualApduLink` in `:nfc-datalink` tests (or in the `:app` interactive diagnostics screen) to pair a `NfcDataLinkSender` with a `NfcDataLinkReceiver`.
2. Configure `LinkFaultConfig` to inject:
   - Random byte corruption (`corruptBytesPerFrame`) to verify Reed-Solomon GF(256) in-place repair.
   - Frame drops (`dropFrameProbability`) to verify CRC-32C + selective-repeat ARQ retransmission.
   - Disconnections (`disconnectAfterFrames`) to verify `PausedWaitingReconnect` state transition and `INS_RESUME_SESSION` checkpoint recovery.
3. Run targeted protocol tests via:
   `.\gradlew.bat :nfc-datalink:testDebugUnitTest --tests "de.hartz.software.nfcdatalink.core.*"`

