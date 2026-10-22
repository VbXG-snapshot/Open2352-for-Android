// SPDX-License-Identifier: Apache-2.0
#include "open2352/consensus.hpp"
#include "open2352/extraction.hpp"
#include "simulated_backend.hpp"
#include <algorithm>
#include <array>
#include <iostream>
#include <stdexcept>
#include <string>
using namespace open2352;
using namespace test_support;
namespace {
void check(bool condition, const char *message) {
    if (!condition)
        throw std::runtime_error(message);
}
struct Sink final : PcmSink {
    std::vector<std::uint8_t> bytes;
    std::vector<SectorPositionEvidence> facts;
    void position_evidence(SectorPositionEvidence fact) noexcept override {
        facts.push_back(fact);
    }
    bool throwing{false};
    bool allocation_failure{false};
    bool throw_after_write{false};
    Cancellation *cancel_after_write{nullptr};
    ReadError append(AudioRange, const std::uint8_t *pcm, ByteCount count) override {
        if (allocation_failure)
            throw std::bad_alloc();
        if (throwing)
            throw std::runtime_error("sink injected failure");
        bytes.insert(bytes.end(), pcm, pcm + count.value);
        if (cancel_after_write)
            cancel_after_write->cancel();
        if (throw_after_write)
            throw std::runtime_error("sink wrote then failed");
        return ReadError::None;
    }
};
struct Backend final : ReadBackend {
    VirtualClock &clock;
    std::string mode;
    std::int64_t shift{0};
    std::vector<ReadRequest> requests;
    std::uint32_t target_reads{0};
    std::uint32_t workset{0};
    std::uint32_t capacity{64};
    Cancellation *cancel_signal{nullptr};
    std::uint32_t speed_calls{0};
    bool lowered{false};
    const ExtractionSession *session{nullptr};
    std::uint64_t peak_charge{0};
    std::uint64_t memory_cap{32ULL * 1024 * 1024};
    // Matching optional backend operation; the baseline scheduler never calls it.
    SpeedRecoveryResponse request_lower_speed(const SpeedRecoveryRequest &request,
                                              const Cancellation &cancel) override {
        ++speed_calls;
        check(request.deadline.milliseconds > clock.time && !cancel.requested(),
              "invalid speed command dispatch");
        if (mode == "SPEED_CANCEL") {
            cancel_signal->cancel();
            return {};
        }
        if (mode == "SPEED_DEADLINE") {
            clock.time = request.deadline.milliseconds;
            return {};
        }
        if (mode == "SPEED_ALLOC")
            throw std::bad_alloc();
        if (mode == "SPEED_THROW")
            throw std::runtime_error("speed exception");
        if (mode == "SPEED_MALFORMED")
            return {SpeedRecoveryStatus::Accepted, 0, 0};
        if (mode == "SPEED_INVALID_ENUM")
            return {static_cast<SpeedRecoveryStatus>(99), 1764, 0};
        if (mode == "SPEED_FAILED")
            return {SpeedRecoveryStatus::Failed, 0, 7};
        if (mode == "SPEED_UNSUPPORTED")
            return {};
        lowered = true;
        return {SpeedRecoveryStatus::Accepted, 1764, 0};
    }
    Backend(VirtualClock &time, std::string name) : clock(time), mode(std::move(name)) {}
    SectorCount maximum_sectors() const noexcept override {
        return {mode == "PROVENANCE_TRUNCATED" ? 12U : 32U};
    }
    ReadResponse read_once(const ReadRequest &request, const Cancellation &) override {
        if (session) {
            peak_charge = std::max(peak_charge, session->memory_used().value);
            check(session->memory_used().value <= memory_cap &&
                      session->memory_used().value >= request.maximum_response_bytes.value,
                  "live allocation charge outside cap");
        }
        if (mode == "AUDIT_SCRATCH") {
            const auto minimum = 144 * sizeof(SectorConsensus) +
                                 144 * 8 * (sizeof(ReadResponse) + 16) + 144 * bytes_per_sector +
                                 2 * sizeof(ExtractionResult) + 32768;
            check(session && session->memory_used().value >=
                                 minimum + request.maximum_response_bytes.value,
                  "nested scratch not covered by working reservation");
        }
        requests.push_back(request);
        if ((mode.compare(0, 6, "SPEED_") == 0 && (!lowered || mode == "SPEED_REPEAT")) ||
            (mode == "PROVENANCE_FAILED" && requests.size() == 1)) {
            ReadResponse failed;
            failed.error = mode == "SPEED_TERMINAL" && requests.size() == 2 ? ReadError::Removed
                                                                            : ReadError::Medium;
            failed.observation = {request.range, request.identity,    request.sequence,
                                  request.pass,  request.cache_epoch, 1};
            return failed;
        }
        if (mode == "GLOBAL_DEADLINE")
            ++clock.time;
        ReadResponse response;
        response.observation = {request.range, request.identity,    request.sequence,
                                request.pass,  request.cache_epoch, 1};
        const bool target = request.range.begin.value < 56 && request.range.end.value > 40;
        if (target)
            ++target_reads;
        else
            workset +=
                static_cast<std::uint32_t>(request.range.end.value - request.range.begin.value);
        if (mode == "MEDIA_CHANGE" && requests.size() == 2) {
            ++response.observation.identity.media_generation;
        }
        if (mode == "TERMINAL" && requests.size() == 2) {
            response.error = ReadError::Removed;
            return response;
        }
        const auto displacement = mode == "DRIFT" && requests.size() != 1 ? shift : 0;
        response.pcm = generate_pcm(request.range, 17, Wave::Deterministic, displacement);
        const auto corrupt_sector = 43LL;
        if (request.range.begin.value <= corrupt_sector &&
            request.range.end.value > corrupt_sector) {
            const auto index =
                static_cast<std::size_t>(corrupt_sector - request.range.begin.value) *
                bytes_per_sector;
            bool corrupt = mode == "PERSISTENT" || mode == "CACHE_UNKNOWN" ||
                           (mode == "CACHE_EVICTION" && workset < capacity) ||
                           (mode == "TRANSIENT" && target_reads == 1);
            if (corrupt) {
                response.pcm[index + 3] ^= 0x80;
                response.pcm[index + 7] ^= 0x40;
            }
            if ((mode == "DROP_TRANSIENT" || mode == "REPEAT_TRANSIENT") && target_reads == 2) {
                const auto start = index + 128;
                if (mode == "DROP_TRANSIENT") {
                    for (auto byte = start; byte + 4 < response.pcm.size(); ++byte)
                        response.pcm[byte] = response.pcm[byte + 4];
                } else {
                    for (auto byte = response.pcm.size(); byte-- > start + 4;)
                        response.pcm[byte] = response.pcm[byte - 4];
                }
            }
        }
        if (mode == "QUEUE_FAIR" || mode == "QUEUE_ENVELOPE" || mode == "QUEUE_SEAM" ||
            mode == "QUEUE_CAP" || mode == "QUEUE_DEADLINE" || mode == "QUEUE_TERMINAL" ||
            mode == "QUEUE_CANCEL") {
            if (mode == "QUEUE_DEADLINE")
                clock.time += 2;
            if (mode == "QUEUE_CANCEL" && request.pass >= 2 && cancel_signal)
                cancel_signal->cancel();
            if (mode == "QUEUE_TERMINAL" && request.pass >= 2) {
                response.pcm.clear();
                response.error = ReadError::Removed;
                return response;
            }
            auto flip = [&](std::int64_t sector) {
                if (request.range.begin.value <= sector && sector < request.range.end.value)
                    response.pcm[static_cast<std::size_t>(sector - request.range.begin.value) *
                                     bytes_per_sector +
                                 8] ^= 0x40;
            };
            if (request.pass == 0) {
                if (mode == "QUEUE_SEAM")
                    flip(request.range.begin.value == 36 ? 55 : 56);
                else {
                    flip(request.range.begin.value == 36 ? 43 : 59);
                    if (mode == "QUEUE_ENVELOPE" && request.range.begin.value == 36)
                        flip(49);
                }
            }
        }
        if (mode == "TAIL_SHIFT" && request.range.begin.value >= 67)
            response.pcm = generate_pcm(request.range, 17, Wave::Deterministic, 1);
        if ((mode == "TAIL_CORRUPT" || mode == "TAIL_AMBIGUOUS") && request.sequence >= 5) {
            const auto sector = 71LL;
            if (request.range.begin.value <= sector && sector < request.range.end.value)
                response.pcm[static_cast<std::size_t>(sector - request.range.begin.value) *
                                 bytes_per_sector +
                             8] ^=
                    static_cast<std::uint8_t>(mode == "TAIL_AMBIGUOUS" ? request.sequence
                                              : request.pass == 0      ? 0x40
                                                                       : 0);
        }
        if (mode == "RETRY_EXPAND" || mode == "RETRY_CAP" || mode == "RETRY_DEADLINE") {
            if (mode == "RETRY_DEADLINE")
                clock.time += 2;
            const auto sector = request.pass == 0 ? 43LL : request.pass == 2 ? 47LL : -1LL;
            if (request.range.begin.value <= sector && sector < request.range.end.value)
                response.pcm[static_cast<std::size_t>(sector - request.range.begin.value) *
                                 bytes_per_sector +
                             8] ^= 0x40;
        }
        if (mode == "JOINT_SEAM") {
            const auto sector = target_reads <= 3 ? 41LL : 40LL;
            if (request.range.begin.value <= sector && sector < request.range.end.value) {
                const auto byte = static_cast<std::size_t>(sector - request.range.begin.value) *
                                      bytes_per_sector +
                                  (sector == 40 ? bytes_per_sector - 4 : 0);
                response.pcm[byte] ^= static_cast<std::uint8_t>(target_reads);
            }
        }
        const auto seam = mode == "QUEUE_AMBIGUOUS" ? 56LL : 48LL;
        if ((mode == "SEAM" || mode == "QUEUE_AMBIGUOUS") && request.range.begin.value <= seam &&
            request.range.end.value > seam) {
            const auto before =
                static_cast<std::size_t>(seam - request.range.begin.value) * bytes_per_sector;
            if (request.pass % 3 == 0)
                response.pcm[before - 4] ^= 1;
            else if (request.pass % 3 == 1)
                response.pcm[before] ^= 1;
            else
                response.pcm[before + 4] ^= 1;
        }
        return response;
    }
};
} // namespace
int main(int argc, char **argv) {
    try {
        check(argc == 2, "case required");
        const std::string name = argv[1];
        const bool local_review = name.compare(0, 6, "LOCAL_") == 0 && name != "LOCAL_BUDGET";
        const auto scenario = local_review ? name.substr(6) : name;
        VirtualClock clock;
        Cancellation cancellation;
        ExtractionPolicy policy;
        if (scenario == "CACHE_UNKNOWN" || scenario == "PREFETCH_CAP")
            policy.publication_policy = PublicationPolicy::RequireQualifiedCache;
        const DeviceIdentity identity{1, 2, 3, 4};
        CacheEvaluation evaluation{identity, CacheState::EvaluatedNonCaching, 1};
        Backend backend(clock, scenario);
        if (local_review)
            evaluation.state = CacheState::Unknown;
        backend.cancel_signal = &cancellation;
        const AudioRange audio{{0}, {300}};
        AudioRange track{{40}, {72}};
        if (scenario == "SPEED_BUDGET")
            policy.maximum_reads = 2;
        if (scenario == "PROVENANCE_MEMORY")
            policy.maximum_memory = {sizeof(ExtractionResult)};
        if (scenario == "PROVENANCE_CAUSE")
            backend.mode = "SPEED_ACCEPTED";
        if (scenario == "PROVENANCE_EVICTION_FAILED") {
            evaluation.state = CacheState::EvaluatedEviction;
            evaluation.cache_bound = {64};
            evaluation.prefetch_bound = {8};
            backend.mode = "TERMINAL";
        }
        if (scenario == "PROVENANCE_SPLIT")
            backend.mode = "SPEED_ACCEPTED";
        if (scenario == "PROVENANCE_REGIONS")
            backend.mode = "QUEUE_SEAM";
        if (scenario == "PROVENANCE_EVICTION") {
            evaluation.state = CacheState::EvaluatedEviction;
            evaluation.cache_bound = {64};
            evaluation.prefetch_bound = {8};
        }
        if (scenario == "QUEUE_CAP") {
            policy.maximum_reads_per_sector = 3;
            backend.mode = "QUEUE_SEAM";
        }
        if (scenario == "QUEUE_DEADLINE")
            policy.local_recovery_time_ms = 10;
        if (scenario == "CACHE_UNKNOWN")
            evaluation.state = CacheState::Unknown;
        if (scenario == "CACHE_EVICTION") {
            evaluation.state = CacheState::EvaluatedEviction;
            evaluation.cache_bound = {64};
            evaluation.prefetch_bound = {8};
        }
        if (scenario == "PROVENANCE_TRUNCATED") {
            track = {{0}, {300}};
            policy.maximum_window_blocks = 2;
        }
        if (scenario == "BOUNDARY")
            track = {{0}, {300}};
        if (scenario == "FIRST")
            track = {{0}, {1}};
        if (scenario == "LAST")
            track = {{299}, {300}};
        if (scenario == "LOCAL_BUDGET") {
            backend.mode = "TRANSIENT";
            policy.maximum_local_recoveries = 1;
        }
        if (scenario == "TAIL_SHIFT" || scenario == "TAIL_CORRUPT" ||
            scenario == "TAIL_AMBIGUOUS") {
            policy.maximum_window_blocks = 2;
            track = {{40}, {88}};
        }
        if (scenario == "WINDOW_TWO")
            policy.maximum_window_blocks = 2;
        if (scenario == "SMALL_ALIGNMENT") {
            policy.alignment_window = {1};
            backend.mode = "DRIFT";
            backend.shift = 2;
        }
        if (scenario == "DRIFT")
            backend.shift = 1176;
        if (scenario == "JOINT_SEAM")
            track = {{40}, {42}};
        if (scenario == "GLOBAL_DEADLINE") {
            policy.total_time_ms = 1;
            policy.local_recovery_time_ms = 1;
            backend.clock.time = 0;
        }
        if (scenario == "PREFETCH_CAP") {
            evaluation.state = CacheState::EvaluatedEviction;
            evaluation.cache_bound = {64};
            evaluation.prefetch_bound = {300};
        }
        if (scenario == "RETRY_CAP")
            policy.maximum_reads_per_sector = 3;
        if (scenario == "RETRY_DEADLINE")
            policy.local_recovery_time_ms = 11;
        Sink sink;
        sink.throwing = scenario == "SINK_THROW";
        sink.allocation_failure = scenario == "SINK_ALLOC";
        sink.throw_after_write = scenario == "SINK_PARTIAL";
        if (scenario == "SINK_CANCEL")
            sink.cancel_after_write = &cancellation;
        ExtractionSession session(identity, audio, policy, evaluation, clock, cancellation);
        backend.session = &session;
        backend.memory_cap = policy.maximum_memory.value;
        const auto result = session.extract(backend, track, sink);
        if (name.compare(0, 6, "SPEED_") == 0 && name != "SPEED_ACCEPTED") {
            const auto expected = scenario == "SPEED_ALLOC"      ? ReadError::MemoryLimit
                                  : scenario == "SPEED_TERMINAL" ? ReadError::Removed
                                  : scenario == "SPEED_CANCEL"   ? ReadError::Cancelled
                                  : scenario == "SPEED_DEADLINE" ? ReadError::Deadline
                                                                 : ReadError::ReadLimit;
            check(result.termination == expected && sink.bytes.empty(),
                  "speed recovery terminal/budget error");
        } else if (scenario == "PROVENANCE_MEMORY") {
            check(result.termination == ReadError::MemoryLimit && backend.requests.empty() &&
                      result.diagnostics.size() == 0 && result.diagnostics.dropped() == 0,
                  "memory failure invented observations");
        } else if (scenario == "SINK_CANCEL") {
            check(result.quality == Quality::Cancelled &&
                      result.termination == ReadError::Cancelled && !sink.bytes.empty(),
                  "sink cancellation falsely completed");
        } else if (scenario == "SINK_ALLOC" || scenario == "SINK_PARTIAL") {
            check(result.termination == (scenario == "SINK_ALLOC" ? ReadError::MemoryLimit
                                                                  : ReadError::Protocol) &&
                      result.quality != Quality::LocallyConsistent,
                  "sink failure promoted");
            check(scenario == "SINK_ALLOC" ? sink.bytes.empty() : !sink.bytes.empty(),
                  "sink external-write limitation hidden");
        } else if (scenario == "TAIL_AMBIGUOUS") {
            // Only the first validated block may be written. The ENTIRE carried
            // [56,72) payload must remain withheld after second-window failure.
            check(result.quality != Quality::LocallyConsistent &&
                      sink.bytes == generate_pcm({{40}, {56}}, 17),
                  "ambiguous full carried tail published");
        } else if (scenario == "SINK_THROW") {
            check(result.termination == ReadError::Protocol && sink.bytes.empty(),
                  "sink exception not deterministic");
        } else if (scenario == "RETRY_DEADLINE") {
            check(result.termination == ReadError::Deadline && sink.bytes.empty() &&
                      clock.time <= 12,
                  "expanded retry renewed deadline");
        } else if (scenario == "RETRY_CAP") {
            check(result.termination == ReadError::ReadLimit && sink.bytes.empty(),
                  "retry merge renewed sector cap");
        } else if (scenario == "QUEUE_CAP" || scenario == "QUEUE_DEADLINE" ||
                   scenario == "QUEUE_TERMINAL" || scenario == "QUEUE_CANCEL") {
            check(result.termination == (scenario == "QUEUE_CAP"        ? ReadError::ReadLimit
                                         : scenario == "QUEUE_DEADLINE" ? ReadError::Deadline
                                         : scenario == "QUEUE_CANCEL"   ? ReadError::Cancelled
                                                                        : ReadError::Removed) &&
                      sink.bytes.empty(),
                  "queue inherited budget/terminal violation");
        } else if (scenario == "GLOBAL_DEADLINE") {
            check(result.termination == ReadError::Deadline && sink.bytes.empty(),
                  "global deadline published late PCM");
        } else if (scenario == "CACHE_UNKNOWN" || scenario == "PREFETCH_CAP") {
            check(result.quality == Quality::Uncertain && sink.bytes.empty(),
                  "unknown cached corruption promoted");
        } else if (scenario == "MEDIA_CHANGE" || scenario == "TERMINAL" ||
                   scenario == "PROVENANCE_EVICTION_FAILED") {
            check(result.quality == Quality::Unrecoverable && sink.bytes.empty(),
                  "terminal identity crossed votes");
        } else if (scenario == "LOCAL_BUDGET" || scenario == "SEAM" || scenario == "JOINT_SEAM" ||
                   scenario == "SMALL_ALIGNMENT" || scenario == "QUEUE_AMBIGUOUS") {
            check(sink.bytes.empty(), "ambiguous seam published pending window");
            check(result.quality != Quality::LocallyConsistent, "resource/seam failure accepted");
        } else if (scenario == "PERSISTENT") {
            check(result.quality == Quality::LocallyConsistent &&
                      sink.bytes != generate_pcm(track, 17),
                  "stable fixed wrong-byte limitation hidden");
        } else {
            check(result.quality == (local_review ? Quality::LocalObservationConsistent
                                                  : Quality::LocallyConsistent) &&
                      sink.bytes == generate_pcm(track, 17),
                  "recoverable fault did not reproduce truth");
        }
        if (local_review) {
            for (const auto &request : backend.requests)
                check(request.cache_epoch == 0, "local review minted epoch");
            for (std::size_t i = 0; i < sink.facts.size(); ++i)
                check(sink.facts[i].lba.value == track.begin.value + static_cast<std::int64_t>(i),
                      "staged position evidence duplicated or omitted");
            if (result.termination != ReadError::None) {
                check(!may_publish(result, policy.publication_policy),
                      "local failed track publishable");
                sink.bytes.clear();
                sink.facts.clear();
                check(sink.bytes.empty() && sink.facts.empty(), "failed consumer retained staging");
            } else
                check(sink.facts.size() ==
                          static_cast<std::size_t>(track.end.value - track.begin.value),
                      "successful local track lost exact evidence");
        }
        if (scenario == "PROVENANCE_EVICTION_FAILED") {
            check(backend.requests.size() == 2 && result.diagnostics.size() == 2 &&
                      backend.speed_calls == 0,
                  "failed eviction invented target/control operation");
            for (const auto &record : result.diagnostics)
                check(record.action == DiagnosticAction::Evict &&
                          record.observation.cache_epoch == 0,
                      "failed eviction counted as target vote");
        }
        if (scenario == "PROVENANCE_EVICTION") {
            std::size_t dispatched = 0;
            for (const auto &record : result.diagnostics)
                if (record.observation.sequence != 0) {
                    const auto &request = backend.requests[dispatched++];
                    check(record.observation.sequence == request.sequence &&
                              record.observation.requested_range.begin.value ==
                                  request.range.begin.value,
                          "eviction dispatch provenance omitted");
                }
            check(dispatched == backend.requests.size(),
                  "eviction commands missing from bounded log");
        }
        if (scenario == "PROVENANCE_CAUSE") {
            bool recovery = false;
            for (const auto &record : result.diagnostics)
                if (record.action == DiagnosticAction::Recover && record.mapped) {
                    check(record.cause == DiagnosticCause::ReadFailure,
                          "successful recovery lost triggering cause");
                    recovery = true;
                }
            check(recovery, "recovery observation missing");
        }
        if (scenario == "PROVENANCE_SPLIT") {
            bool split = false;
            for (const auto &record : result.diagnostics)
                split = split || static_cast<int>(record.action) == 6;
            check(split, "chunk subdivision provenance omitted");
        }
        if (scenario == "PROVENANCE_REGIONS" || scenario == "PROVENANCE_SPLIT") {
            for (const auto &record : result.diagnostics)
                if (record.observation.sequence == 0 &&
                    record.action != DiagnosticAction::LowerSpeed) {
                    check(record.cause != DiagnosticCause::None &&
                              record.deadline.milliseconds == 30000 &&
                              record.maximum_target_attempts <= 8,
                          "region mutation changed inherited budget");
                }
        }
        if (scenario == "PROVENANCE_REGIONS") {
            bool created = false, merged = false, retired = false;
            for (const auto &record : result.diagnostics) {
                created = created || static_cast<int>(record.action) == 4;
                merged = merged || static_cast<int>(record.action) == 5;
                retired = retired || static_cast<int>(record.action) == 7;
            }
            check(created && merged && retired, "region lifecycle provenance omitted");
        }
        if (scenario == "RETRY_EXPAND") {
            bool expanded = false;
            for (const auto &request : backend.requests)
                expanded = expanded || (request.pass > 2 && request.range.end.value >= 52);
            check(expanded, "retry guard disagreement failed to expand region");
        }
        if (scenario == "QUEUE_FAIR") {
            check(backend.requests.size() >= 6 && backend.requests[4].range.end.value < 56 &&
                      backend.requests[5].range.begin.value >= 53,
                  "later block starved behind first recovery region");
        }
        if (scenario == "QUEUE_ENVELOPE") {
            check(backend.requests.size() >= 5 && backend.requests[4].range.begin.value <= 38 &&
                      backend.requests[4].range.end.value >= 55,
                  "difference envelope replaced with single-sector mismatch reread");
        }
        if (scenario == "QUEUE_SEAM") {
            bool spanning = false;
            for (const auto &request : backend.requests)
                spanning = spanning || (request.pass >= 2 && request.range.begin.value <= 50 &&
                                        request.range.end.value >= 62);
            check(spanning, "seam recovery not merged across payload blocks");
        }
        if (name.compare(0, 6, "SPEED_") == 0) {
            const auto calls = scenario == "SPEED_TERMINAL" || scenario == "SPEED_BUDGET" ? 0U : 1U;
            check(backend.speed_calls == calls, "speed fallback absent or repeated");
            if (scenario == "SPEED_ALLOC" || scenario == "SPEED_CANCEL" ||
                scenario == "SPEED_DEADLINE" || scenario == "SPEED_TERMINAL" ||
                scenario == "SPEED_BUDGET")
                check(backend.requests.size() == 2, "I/O followed terminal speed/read outcome");
            check(result.reads == backend.requests.size() + calls,
                  "speed operation escaped shared command budget");
            std::size_t controls = 0;
            for (const auto &record : result.diagnostics) {
                if (record.action != DiagnosticAction::LowerSpeed)
                    continue;
                ++controls;
                const auto wanted = scenario == "SPEED_UNSUPPORTED" || scenario == "SPEED_CANCEL" ||
                                            scenario == "SPEED_DEADLINE"
                                        ? SpeedRecoveryStatus::Unsupported
                                    : (scenario == "SPEED_FAILED" || scenario == "SPEED_ALLOC" ||
                                       scenario == "SPEED_THROW" || scenario == "SPEED_MALFORMED" ||
                                       scenario == "SPEED_INVALID_ENUM")
                                        ? SpeedRecoveryStatus::Failed
                                        : SpeedRecoveryStatus::Accepted;
                check(record.speed.status == SpeedRecoveryStatus::Accepted ||
                          record.speed.requested_kib_per_second == 0,
                      "rejected speed reported changed request");
                check(record.speed.status == wanted && record.observation.cache_epoch == 0 &&
                          !record.mapped,
                      "speed outcome invented independence");
            }
            check(controls == calls, "speed provenance absent or duplicated");
        }
        if (scenario == "PROVENANCE_TRUNCATED")
            check(result.diagnostics.size() == 64 &&
                      result.diagnostics.dropped() == backend.requests.size() - 64,
                  "truncated diagnostics concealed records");
        if (scenario == "PROVENANCE" || scenario == "PROVENANCE_FAILED") {
            std::size_t i = 0;
            for (const auto &record : result.diagnostics) {
                if (record.observation.sequence == 0)
                    continue;
                const auto &request = backend.requests[i++];
                check(record.observation.sequence == request.sequence &&
                          record.observation.pass == request.pass &&
                          record.observation.requested_range.begin.value ==
                              request.range.begin.value &&
                          record.observation.identity == identity &&
                          record.observation.cache_epoch == request.cache_epoch,
                      "provenance fabricated request identity");
                if (i == 1 && scenario == "PROVENANCE_FAILED")
                    check(record.backend_error == ReadError::Medium, "failed I/O cause omitted");
                else
                    check(record.mapped &&
                              record.evidence == IndependenceEvidence::EvaluatedNonCaching,
                          "successful mapping/evidence omitted");
            }
        }
        check(session.memory_used().value == 0, "fault path retained memory");
        if (result.quality == Quality::LocallyConsistent) {
            bool first_pass = false;
            bool second_pass = false;
            std::uint64_t prior = 0;
            for (const auto &request : backend.requests) {
                first_pass = first_pass || request.pass == 0;
                second_pass = second_pass || request.pass == 1;
                const bool failed_target =
                    (scenario == "PROVENANCE_FAILED" && request.sequence == 1) ||
                    ((scenario == "SPEED_ACCEPTED" || scenario == "PROVENANCE_SPLIT" ||
                      scenario == "PROVENANCE_CAUSE") &&
                     request.sequence <= 2);
                if (request.cache_epoch != 0 && !failed_target) {
                    check(request.cache_epoch > prior,
                          "epoch not tied to distinct successful target I/O");
                    prior = request.cache_epoch;
                }
                check(contains(audio, request.range), "mixed-mode/lead boundary entered");
            }
            check(first_pass && second_pass, "actual passes absent");
        }
        std::cout << "PASS " << name << " quality=" << static_cast<int>(result.quality)
                  << " reads=" << result.reads << " recoveries=" << result.recoveries
                  << " peak_charge=" << backend.peak_charge
                  << " result_bytes=" << sizeof(ExtractionResult) << '\n';
        return 0;
    } catch (const std::exception &error) {
        std::cerr << "FAIL " << error.what() << '\n';
        return 1;
    }
}
