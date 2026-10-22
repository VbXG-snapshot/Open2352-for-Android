// SPDX-License-Identifier: Apache-2.0
#pragma once
#include "policy.hpp"
#include "result.hpp"

namespace open2352 {
// A value snapshot bound to device/firmware/bridge/media and evaluated method.
// Constructed only by a future qualified evaluator, never inferred from timings.
struct CacheEvaluation {
    DeviceIdentity identity;
    CacheState state{CacheState::Unknown};
    std::uint64_t method_key{0};
    SectorCount cache_bound{0};
    SectorCount prefetch_bound{0};
};
enum class ProbeExecution : std::uint32_t {
    NotRun = 0,
    Completed = 1,
    Incomplete = 2,
    Failed = 3,
    Cancelled = 4
};
enum class CacheStrategy : std::uint32_t {
    None = 0,
    HeuristicRemoteRead = 1,
    QualifiedNonCaching = 2,
    QualifiedEviction = 3
};
struct ProbeBudgetConsumption {
    std::uint64_t elapsed_ms{0};
    SectorCount sectors{0};
    std::uint32_t commands{0};
};
struct CacheClues {
    bool matching_pcm{false};
    std::uint32_t timing_samples{0};
    std::uint32_t discrepant_targets{0};
    std::uint32_t skipped_targets{0};
};
// Completed probe != qualified cache. Timings and matching bytes are clues only.
struct CacheAssessment {
    ProbeExecution execution{ProbeExecution::NotRun};
    std::uint32_t method_version{0};
    DeviceIdentity identity{};
    ProbeBudgetConsumption consumed{};
    CacheClues clues{};
    CacheStrategy suggested_strategy{CacheStrategy::None};
    std::optional<CacheEvaluation> qualification;
    ReadError termination{ReadError::None};
    bool qualified_for(DeviceIdentity expected) const noexcept;
};
class EpochLedger {
  public:
    explicit EpochLedger(DeviceIdentity identity) : identity_(identity) {}
    // Trusted caller boundary, NOT a validator of physical I/O. Future Stage5
    // must supply actual distinct successful budgeted observations: evaluated
    // noncaching target reads or legal nonoverlapping eviction outside target/
    // guards/prefetch, B+P+32 sectors, <=4096 sectors and <=10s (global deadline
    // may shorten this). Flags alone are never sufficient evidence for quality.
    bool establish(const CacheEvaluation &evaluation, bool completed,
                   SectorCount legal_nonoverlapping_audio_sectors) noexcept;
    std::uint64_t epoch() const noexcept {
        return epoch_;
    }
    IndependenceEvidence evidence() const noexcept {
        return evidence_;
    }

  private:
    const DeviceIdentity identity_;
    std::uint64_t epoch_{0};
    IndependenceEvidence evidence_{IndependenceEvidence::Unknown};
};
// Contract boundary only, not extraction/scheduling/alignment. No ownership of
// USB, Android, output files or retries. Noncopyable, exclusive worker calls.
// Identity/audio extent frozen at creation. Output buffer is caller-owned and
// must be charged to the shared ledger until its storage is destroyed, then
// caller releases response.memory_charge exactly once. No automatic ledger
// release occurs on response destruction. Budget/cancellation (and budget's
// clock) must outlive session and all retained charges. No concurrent calls;
// only cancellation signaling is thread-safe. Moving PCM transfers its charge.
// Media/identity invalidation is sticky even when Cancelled/Deadline wins outward
// error. Failures destroy PCM and release charge before returning; reads remain
// charged once dispatched, including malformed results and backend exceptions.
class ReadSession {
  public:
    ReadSession(DeviceIdentity identity, AudioRange continuous_audio, SharedBudget &budget,
                const Cancellation &cancellation);
    ReadSession(const ReadSession &) = delete;
    ReadSession &operator=(const ReadSession &) = delete;
    ReadResponse read_once(ReadBackend &backend, AudioRange range, std::uint32_t pass = 0,
                           std::uint64_t cache_epoch = 0,
                           std::optional<MonotonicDeadline> command_deadline = std::nullopt);

    std::uint64_t successful_observations() const noexcept {
        return successful_observations_;
    }

  private:
    std::uint64_t successful_observations_{0};
    const DeviceIdentity identity_;
    const AudioRange audio_;
    SharedBudget &budget_;
    const Cancellation &cancellation_;
    bool invalidated_{false};
};
} // namespace open2352
