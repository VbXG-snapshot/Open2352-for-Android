# Native extraction module

Experimental. Hardware/device compatibility, source/license review and remaining acceptance gates are not certified by this documentation. Internal execution logs have been removed.

## Build, test and install

From `Open2352`, using CMake >=3.22 and a C++17 compiler:

```powershell
cmake -S native/cdda_secure -B build/cdda-secure -DBUILD_TESTING=ON
cmake --build build/cdda-secure --config Debug
ctest --test-dir build/cdda-secure -C Debug --output-on-failure
cmake --build build/cdda-secure --config Release
ctest --test-dir build/cdda-secure -C Release --output-on-failure
cmake --install build/cdda-secure --config Release --prefix build/cdda-secure-install
cmake -S native/cdda_secure/tests/consumer -B build/cdda-secure-consumer -DCMAKE_PREFIX_PATH="<absolute install prefix>"
cmake --build build/cdda-secure-consumer --config Release
ctest --test-dir build/cdda-secure-consumer -C Release --output-on-failure
```

Single-config generators require separate Debug/Release builds with `CMAKE_BUILD_TYPE`. Exported target: `Open2352::cdda_secure`; package: `find_package(Open2352Secure CONFIG REQUIRED)`. Library and tests use strict `/W4 /WX /permissive-` on MSVC, or `-Wall -Wextra -Wpedantic -Werror`. The example and installed consumer also use the corresponding strict warnings. Format all module C++ with the module `.clang-format`; gate with `clang-format --dry-run --Werror`.

## Modules and current algorithm

- `reader.hpp`, `src/reader.cpp`: units, PCM encoding, single-command response validation, sticky identity invalidation, and a trusted epoch declaration ledger.
- `policy.hpp`, `src/policy.cpp`: finite policy validation and shared operation accounting.
- `result.hpp`, `src/report.cpp`: conservative quality/termination vocabulary; external verification defaults to not performed.
- `session.hpp`: immutable identity/audio snapshot and borrowed lifetime contract.
- `examples/backend_example.cpp`: standalone successful synthetic backend and buffer accounting; also built as an installed consumer.
- `tests/`: own runner and synthetic, seeded absolute-frame PCM fault models; no imported fixtures.

Stage 5 adds `alignment.hpp`/`alignment.cpp` (bounded integer-frame matching with bilateral anchors and content-equivalent ambiguity), `consensus.hpp`/`consensus.cpp` (four complete-sector candidates and distinct-epoch acceptance), `cache_policy.hpp`/`cache_policy.cpp` (actual legal disjoint eviction I/O and identity-bound model evidence), `extraction.hpp`/`scheduler.cpp` (two-pass layout, retained observations, sector/seam checks and pending tail), and `playback.hpp`/`playback.cpp` (read-only playback, pause and bounded retries). Reader commands can carry a tighter local deadline; global budget remains authoritative.

The continuation adds bounded 8-sector context rereads, full-overlap difference envelopes expanded by one sector, rotating sector-local disagreement rereads, resolved-region deadline lifecycle, backend-cap payload shrinking, configured candidate/comparison limits, allocation-free terminal suspects, charged playback history and playback/cross-block relative alignment. Tests additionally exercise separated and dense conflicts, transient dropped/repeated frames, joint seam rejection, actual eviction/prefetch I/O, boundaries, identity changes, virtual comparison deadlines and instrumented cancellation. Virtual cancellation measurements describe an injected comparison-clock model; the host latency smoke measurement is not a worst-case device guarantee.

The scheduler now owns one persistent window-wide recovery queue, sector attempt/deadline ledgers, and retained observations instead of running a per-block recovery loop. A/B alignment difference envelopes seed bounded overlapping regions; cross-block seam deficiencies also enqueue joint ranges. Distinct unresolved jobs rotate; large jobs are served in bounded chunks, with medium failures shrinking 16 to 4 to 1 sectors. Region retirement requires consensus and adjoining seams. Merges never reset sector totals or deadlines. Seam observations deduplicate epochs. One tail block, its consensus, attempts, deadline and overlapping observations carry into the next window. New windows contain at most eight TOTAL live payload blocks, including that tail; configuration requires at least two blocks so a complete payload tail and the next payload fit without deadlock; one-block configuration returns InvalidPolicy before I/O; no current-window output reaches the sink while any region remains unresolved. Terminal/cancel/deadline paths destroy retained PCM before releasing reservations. An exact module inventory gate checks unique `per_file_inventory` entries against direct files.

See [API and integration](API.md) for error precedence, exception diagnostics, ownership, memory accounting and future policy obligations. The minimal file inventory is in `source_manifest.json`; it is not a source or licensing certification.

## Quality and limitations

A complete single read is `ReadOnly`, never automatically `LocallyConsistent`. The partial extraction scheduler grants `LocallyConsistent` only after its implemented alignment, epoch, sector and seam checks; this label is experimental and does not imply all Stage 5 acceptance requirements are implemented. Candidate-bearing resource exhaustion is uncertain; absence of candidates with media failure is unrecoverable; removal is terminal. No external database verification is performed.

Tests model transient/persistent flips, same-layout cached corruption, fixed/seeded offsets, missing/repeated frame mappings, silence/periodicity, short reads, backend errors, cancellation, deadline and changed identity. They do not measure hardware compatibility, physical cache independence, bit-perfect recovery, confidence percentages, Paranoia/EAC equivalence, or CIRC/Reed–Solomon decoding. Stable identical wrong PCM can be indistinguishable from correct PCM. The cached fixture is not a general capacity/prefetch model.

The backend is trusted to enforce allocation cap and remaining deadline **before** allocation/I/O. Postconditions cannot undo an over-allocation already made by a faulty adapter. Blocking I/O cancellation is limited by its dispatched remaining timeout. Memory accounting is explicit, not automatic RAII; copying or retaining PCM without charging additional storage is prohibited. The caller must account for candidates, pending output, logs and backend scratch memory too. No hardware, Android packaging, JNI, writer integration or Stage5 acceptance is claimed.
