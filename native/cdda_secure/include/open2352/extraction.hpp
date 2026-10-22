// SPDX-License-Identifier: Apache-2.0
#pragma once
#include "cache_policy.hpp"
#include "consensus.hpp"
#include <memory>
namespace open2352 {
// Synchronous borrowed sink, writer-independent. append copies/consumes before
// return and must separately budget any retained storage. A track is publishable
// only after may_publish(final_result, chosen_policy); both qualified quality 1
// and unverified local quality 5 are policy-dependent. Prior append calls are staged.
// bad_alloc maps to MemoryLimit, other exceptions to Protocol. Session cannot
// undo external writes before an error/exception; sink must own transactional staging.
class PcmSink {
  public:
    virtual ~PcmSink() = default;
    virtual bool wants_candidate_diagnostics() const noexcept { return false; }
    virtual void candidate_diagnostic(Lba, const SectorConsensus::Support &, std::uint32_t,
                                      std::uint32_t, bool) noexcept {}
    virtual ReadError append(AudioRange range, const std::uint8_t *pcm, ByteCount bytes) = 0;
    // Exact committed/staged output-sector facts, not truncated diagnostics.
    // Consumer budgets retained storage. Resolved is NOT corrected until whole
    // track publication; abandon these facts on terminal failure/cancellation.
    virtual void position_evidence(SectorPositionEvidence) noexcept {}
    // Discovery events survive terminal track failure, independently of staged facts.
    virtual void observed_position_evidence(SectorPositionEvidence) noexcept {}
    // Acceptance includes clean sectors so probe-only discrepancies can be resolved.
    virtual void accepted_position_evidence(SectorPositionEvidence) noexcept {}
};
class ExtractionSession {
  public:
    ExtractionSession(DeviceIdentity identity, AudioRange audio, ExtractionPolicy policy,
                      CacheEvaluation evaluation, const MonotonicClock &clock,
                      const Cancellation &cancellation);
    ExtractionSession(DeviceIdentity identity, AudioRange audio, ExtractionPolicy policy,
                      CacheEvaluation evaluation, const MonotonicClock &clock,
                      const Cancellation &cancellation, SharedBudget &task_budget);
    ExtractionSession(DeviceIdentity identity, AudioRange audio, ExtractionPolicy policy,
                      const CacheAssessment &assessment, const MonotonicClock &clock,
                      const Cancellation &cancellation, SharedBudget &task_budget);
    ExtractionSession(const ExtractionSession &) = delete;
    ExtractionSession &operator=(const ExtractionSession &) = delete;
    ExtractionResult extract(ReadBackend &backend, AudioRange track, PcmSink &sink,
                             bool explicitly_unverified_fast = false);
    ByteCount memory_used() const noexcept {
        return budget_.memory_used();
    }

  private:
    const DeviceIdentity identity_;
    const AudioRange audio_;
    const ExtractionPolicy policy_;
    const CacheEvaluation evaluation_;
    const MonotonicClock &clock_;
    const Cancellation &cancellation_;
    std::unique_ptr<SharedBudget> owned_budget_;
    SharedBudget &budget_;
    ReadSession reader_;
    CacheReader cache_;
    CacheStrategy strategy_{CacheStrategy::None};
    ReadError assessment_error_{ReadError::None};
    bool used_{false};
};
} // namespace open2352
