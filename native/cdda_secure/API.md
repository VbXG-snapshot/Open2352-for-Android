# Native extraction module

Experimental. Hardware/device compatibility, source/license review and remaining acceptance gates are not certified by this documentation. Internal execution logs have been removed.

## Units and legal input

`AudioRange` is a nonnegative, nonempty half-open LBA interval `[begin, end)`. Supply only a TOC-confirmed continuous audio extent; no data-track, lead-in/out or speculative negative-LBA context. Requests must fit that immutable extent and `ReadBackend::maximum_sectors()`. `pcm_bytes` rejects invalid or overflowing conversions. PCM is 44.1 kHz, signed 16-bit stereo, explicitly little endian: 1 sector = 588 complete stereo frames = 2352 bytes; 1 stereo frame = 4 bytes. `encode_stereo_frame` accepts unaligned byte destinations; the caller provides at least 4 writable bytes.

Clock/deadline units are relative monotonic milliseconds, using the same borrowed clock across every participant. `DeviceIdentity` contains opaque caller-provided device, firmware, bridge and media-generation keys. A changed key invalidates the old session; the caller must construct a fresh identity/session for new media rather than reuse old evidence.

## Borrowed dependencies and exclusive worker

`SharedBudget` borrows its `MonotonicClock`. `ReadSession` borrows `SharedBudget` and `Cancellation`; these and the clock must outlive the session and all outstanding charges. Each backend is borrowed for the synchronous `read_once` call, and must not retain request/cancellation references beyond that call. Backend-owned transport resources must remain alive until the worker and any blocking command really finish. Only cancellation signaling is cross-thread-safe. Session, budget, epoch ledger and backend have a single exclusive worker; do not concurrently call or mutate them. No locks, USB ownership, hidden media retries or output-file ownership are added here.

Cancellation is checked before dispatch and after backend return. A blocking call cannot be forcibly interrupted by this API: the adapter must obey the supplied remaining deadline, including recovery and fragmented I/O, without resetting it. Cancellation wins over deadline under `SharedBudget::status`. Already invalidated sessions reject new calls as `StaleIdentity`, before any dispatch. Invalid request/policy/resource failures before dispatch carry sequence zero and consume no read.

## Response and error diagnostics

A backend returns its expected failure in `ReadResponse::error` and fills `observation` with the request range, identity, shared sequence, pass, epoch and elapsed milliseconds. It must honor `maximum_response_bytes` before allocating and the remaining deadline before I/O. Capacity, not just vector size, must stay within the cap. One backend call is one media command, without hidden media retries; device-layer transport recovery remains backend-owned and must share the command deadline. `TransportContext` preserves backend-defined native and recovery codes and attempted/succeeded flags; zero code means unavailable. Numeric fields avoid allocating diagnostic strings on low-memory paths.

Session output separates:

- `backend_error`: the exact returned backend error, never replaced by timeout/cancellation or malformed response classification.
- `termination_error`: post-I/O budget/cancellation state.
- `postcondition_error`: stale identity, malformed metadata/capacity, short read, or exception contract failure.
- `error`: outward precedence: termination, then postcondition, then backend cause.
- `backend_observation`: optional unmodified returned observation, including invalid metadata for investigation. Absent when the backend threw or was not dispatched.
- `observation`: authoritative dispatched request range, expected identity, charged shared sequence, pass and epoch. It remains traceable on **every** postdispatch failure; elapsed time comes from the raw backend response, or zero when unavailable.
- `exception`: `None`, `ContractViolation`, or `AllocationFailure`.

Device failures must be returned, not thrown. `std::bad_alloc` maps to `MemoryLimit` plus `AllocationFailure`; all other exceptions map to `Protocol` plus `ContractViolation`, not invented `Transport` failures. On exception no returned backend cause or observation is fabricated. A simultaneous cancellation/deadline still wins outward status while exception/postcondition diagnostics remain available. Every dispatched exception consumes its already charged read sequence and frees its PCM reservation.

`Removed`, `NoMedia`, `UnitAttention`, returned `StaleIdentity`, or a mismatched identity latch session invalidation **independently** of outward precedence. Even a late cancelled/deadline response invalidates future use. No future backend dispatch is made from that session. Any failed response destroys all returned PCM capacity before releasing its reservation; it must not supply candidate bytes.

## Explicit memory accounting and successful example

Before dispatch the session reserves the full requested byte amount. A successful response exposes that exact amount in `memory_charge` (one sector: 2352 bytes, two: 4704); ledger use stays nonzero while the buffer is alive. Failed responses have zero charge after destroying storage. Response destruction does **not** automatically release the ledger: caller accounting is explicit.

Run `backend_example`, or the installed consumer test. It demonstrates a successful synthetic one-sector read, prints `live PCM charge = 2352 bytes`, destroys vector storage using an empty-vector swap, then calls `budget.release(charge)` exactly once and prints zero. `clear()` alone is insufficient because capacity survives. A moved PCM buffer transfers the same reservation; a copied buffer requires a separate reservation first. Do not release while any covered storage is retained. The budget/clock must survive until all charges are released. An overrelease poisons the ledger as `MemoryLimit`; it does not silently reset accounting.

Backend scratch buffers/copies, retained candidates, queued logs and pending output require separate reservations. The pre-dispatch response reservation alone is not a complete scheduler memory implementation. Postcondition cap checks detect adapter errors but cannot retroactively prevent a malicious or faulty adapter allocation.

## Policy and trusted epoch boundary (Stage5 obligations, not implementation)

Policy intervals are inclusive: reads 1..65536; local recoveries 1..1024; target reads/sector 1..8; total duration 1..3600000 ms; local duration 1..30000 ms and <=total; memory 2352..33554432 bytes; alignment 1..1176 stereo frames; cancellation check interval 1..4096 frames; distinct candidates 1..4; window blocks 2..8 (one complete pending payload tail plus capacity to progress). The shared ledger enforces global reads/recoveries, total deadline and explicit memory. The continuation scheduler also enforces per-target read counts inherited through shrinking, local recovery deadlines, configured alignment comparison intervals and candidate limits. Configured multi-block window scheduling and cancellation coverage outside alignment are implemented and mapped above; field validation alone is not the evidence for these behaviors. Terminal suspects use inline fixed-capacity storage, not an uncharged vector allocation.

`EpochLedger::establish` validates caller-declared evaluated identity, nonzero method key, completion, representable epoch, and bounded declared eviction volume. It is a **trusted caller boundary**, not a physical I/O verifier. `EvaluatedNonCaching` requires actual distinct successful target observations under that evaluated model. `EvaluatedEviction` requires actual distinct successful reads in legal nonoverlapping audio outside target, guards and prefetch: at least B+P+32 sectors, at most 4096 sectors and at most 10 seconds, further tightened by global remaining time. All those reads must consume real shared read/time/memory budgets. Cancelled, short, failed, repeated or out-of-range reads must not count. Bare completion flags/counts, clock differences, USB reset or repeated CDBs cannot establish physical independence or promote quality. Unknown cache state remains unknown. `CacheReader` implements the budgeted legal eviction scheduler described above and retains observation metadata; no real-hardware cache evaluator is implemented. The trusted `EpochLedger` declaration API is not used to qualify scheduler votes.

Single-epoch slicing cannot multiply evidence. Identity changes forbid evidence reuse. Future locally-consistent quality needs approved multi-epoch alignment/content/seam evidence; stable consistent corruption remains a known limitation. External verification remains not performed. Future integration must preserve actual worker completion, borrowed device lifetime and output publication rules; no JNI, Android or writer changes are made by this Stage4 module.
