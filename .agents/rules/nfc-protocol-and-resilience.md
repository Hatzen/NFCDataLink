# NFC Protocol, FEC, Compression & Resumability Rules

1. **ISO 7816-4 APDU Protocol Framing**:
   - Use standard ISO 7816-4 APDU headers (`CLA = 0x80` proprietary class, `INS` for protocol phase, `P1`/`P2` for flags/window control) and status words (`0x9000` OK, `0x61XX` more data, `0x6982` security status not satisfied, `0x6985` filter/conditions of use not satisfied, `0x6A80` corrupted data / CRC or FEC failure requesting retransmit, `0x6A86` invalid parameters).
   - Probe `IsoDep.maxTransceiveLength` and `IsoDep.isExtendedLengthApduSupported` dynamically upon tag connection. Support Extended Length APDUs (up to 65,535 bytes) for high-speed NFC controllers and automatic step-down to 240-byte short APDU chunks if the hardware or OS rejects extended frames.

2. **Compression Pipeline**:
   - Support `CompressionMode`: `NONE`, `DEFLATE_FAST`, `DEFLATE_MAX`, `GZIP`, and `AUTO` (smart per-chunk compression that compares compressed size vs. raw size and sets a per-chunk compression flag bit so incompressible data never expands).

3. **Forward Error Correction (FEC) & Checksums**:
   - Every chunk frame carries a `CRC-32C` header/frame checksum for fast corruption detection.
   - When FEC is enabled (`FecLevel.LIGHT`, `FecLevel.MEDIUM`, `FecLevel.HIGH`), encode chunks using systematic Reed-Solomon over $\text{GF}(2^8)$ (primitive polynomial `0x11D`) so byte errors within a frame are corrected without retransmission, and parity shards across chunk groups can reconstruct dropped frames.

4. **Resumable Sessions & Reconnection**:
   - Never treat `TagLostException` or `HostApduService.onDeactivated` as a fatal error during an active transfer.
   - Persist session state (`SessionCheckpoint`) and received chunk `BitSet` to disk so reconnecting at any time resumes from the next unacknowledged chunk via `INS_RESUME_SESSION`.

