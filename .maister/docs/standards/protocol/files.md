## Files

The file-transfer protocol: seals, transfers, chunks. The designs of record are docs/modules/envelope-redesign.md §5
(the seal/hop model) and docs/modules/file/design.md (the whole of file transfer); they agree.
The routing side (routing/file/, the routing file stores) was reviewed and cleaned up in November 2026, and the
orchestrator side (orchestrator/file/, runtime/file and the file-send path) was reviewed afterwards: docs/history/file/cleanup.md
records the first review and its decisions, docs/history/file/orchestrator-cleanup.md the second, and its follow-up
review is docs/history/file/code-review-report.md. docs/modules/file/design.md describes the resulting steady state. The file
code is part of the reviewed exemplar.

### File grains: fileId (orchestrator), sealId (routing), transferId (routing)

File transfer has three grains with distinct owners. **File** (`fileId`) — content identity, block-hashed, owned by the
orchestrator. **Seal** (`sealId`) — one file sealed for one target device by one origin, end-to-end, owned by routing.
**Transfer** (`transferId`) — one hop between two devices moving a range of one seal's chunks, owned by routing. The
transfer machinery only ensures every chunk it described arrives; what the receiving end does with chunks is its sink's
business, and where the sending end gets them is its source's.

Source: envelope-redesign.md §5.1.

### One seal per (file, target device); a serve always mints a fresh seal

A seal is made once per (file, target device) at the origin when the push starts and kept until it expires; it is never
re-made for the same push — the direct transfer and every relay deposit carry the same seal bytes. `sealId` is the
contentId of the OFFER content (SHA-256 of the seal bytes), so nobody can swap a seal under an id. A serve (REQUEST)
always mints a fresh seal — the requester may hold a seal it can no longer open (the crash edge), and a fresh seal never
loops. Seal expiry is fixed at creation (createdAt + fileTransferTtl) and used by every transfer at every hop.

Source: envelope-redesign.md §5.2, §6.

### The seal key never leaves routing and protection

The seal key (`SealKey`, 32 bytes, ChaCha20-Poly1305) travels only inside the ratchet-encrypted seal; the seal is the
only carrier of the seal key, and the key never leaves routing and protection.

Source: envelope-redesign.md §6.

### Chunk AEAD binds the byte range; placement from what decrypts

Chunk AEAD binds the byte range, not the transfer: key = the seal key, AAD = (`sealId`, `offset` u64, `length` u32). The
target takes the offset from what decrypts, never from the hop's claimed shape, so a lying relay produces a decrypt
failure, not a write at the wrong place; any chunk that decrypts is placed by its offset and checked against totalBytes.
Chunkings may differ between transfers of one seal (ciphertext cannot be re-chunked); a transfer covers a contiguous
byte range ending at totalBytes (suffixes stay, resume moves only byteFrom). Chunks follow their OFFER at every hop — a
chunk for an unknown `transferId` is DECLINED, never stored.

Source: envelope-redesign.md §5.3, §6.

### Relay forwards only a whole transfer; DECLINED is read by what it answers

A relay admits the OFFER (hop source == origin), stores the seal bytes once and each chunk's ciphertext, ACKs chunks
with its coverage, answers DECLINED for an unknown `transferId`, an index outside the shape or a wrong ciphertext
length, and forwards only when whole (every chunk of its inbound transfer present). A DECLINED is read by what it
answers: on a direct OFFER from the target it refuses the file (terminal for that device); on a relay's OFFER the depot
is full (next relay); on a chunk the hop is gone at that end (the hop ends quietly). A user cancel ends every live
transfer of the seal and the seal itself.

Source: envelope-redesign.md §5.4, §5.7.

### Completion: hop-level ACKs, seal-level HANDED_OFF and DELIVERED

A hop ends when its receiver holds every chunk of it (every chunk ACKed, or one coverage ACK covering the whole shape) —
there is no per-hop COMPLETE. A seal is HANDED_OFF when the target's ACKed prefix and one relay's whole remainder cover
the file; the origin then stops pushing directly. A seal is DELIVERED when a COMPLETE (sealId) reaches the origin or its
direct transfer finishes. Otherwise the seal expires; the pull path (REQUEST) is the backstop. Delivery is proven only
by a COMPLETE or the direct transfer finishing.

Source: envelope-redesign.md §5.6, §6.

### Incoming seal row is written the moment the seal opens

At the target, an OFFER with a known `sealId` is never decrypted (the transfer is bound to the stored seal, the OFFER is
ACKed; if the file is already READY, a coverage ACK covering everything ends the hop). An OFFER with a new `sealId` is
opened with the origin's session and the incoming seal row is written as soon as it opens, before `checkOffer` — so a
DEFER from the receive engine costs nothing and a redelivered OFFER never touches the ratchet. The routing header's
finalTarget must be us.

Source: envelope-redesign.md §5.5.

### Seal registry owns seals; hops never emit account events

A seal registry (routing) owns seals at the origin — creation, deposit round, HANDED_OFF, COMPLETE, expiry,
account-level events. Hops report to it; they never emit account events themselves. ACK and CANCEL are hop packets
addressed by `transferId`; COMPLETE is the only seal-level packet; REQUEST is sealed, direct-only, one candidate at a
time.

Source: envelope-redesign.md §5.7, §5.8.

### fileId stays off the wire

`fileId` stays off the wire everywhere except inside sealed content (the seal, REQUEST) and the large path's PULL
frame. File facts only inside the seal: no chunk size, no transfer data.

Source: envelope-redesign.md §4, §5.2.
