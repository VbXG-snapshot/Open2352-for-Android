// SPDX-License-Identifier: Apache-2.0
#pragma once
#include "policy.hpp"
#include <array>

namespace open2352 {
// ID 1 retains cache-qualified meaning; ID 5 is local observation consistency only.
enum class Quality : std::uint32_t {
    ReadOnly = 0,
    LocallyConsistent = 1,
    Uncertain = 2,
    Unrecoverable = 3,
    Cancelled = 4,
    LocalObservationConsistent = 5
};
enum class LocalConsistency : std::uint32_t {
    Unresolved = 0,
    NoObservedDiscrepancy = 1,
    RecoveredByLocalConsensus = 2
};
enum class BitPerfect : std::uint32_t { Unverified = 0 };
enum class RecoveryBasis : std::uint32_t { None = 0, LocalObservations = 1, QualifiedEpochs = 2 };
enum class ExternalVerification { NotPerformed };
enum class CacheState { Unknown, Suspected, EvaluatedNonCaching, EvaluatedEviction };
enum class IndependenceEvidence { Unknown, EvaluatedNonCaching, EvaluatedEviction };
enum class QualityReason {
    NotVerified,
    CacheIndependenceUnknown,
    AlignmentAmbiguous,
    BoundaryContextMissing,
    ConflictingCandidates,
    ResourceExhausted,
    DeviceFailure
};
// A logical output-sector fact. Exact deduplicated storage is task 4, not diagnostics.
// Resolved is a local-rule conclusion, counted as corrected only after publication.
struct SectorPositionEvidence {
    Lba lba{};
    bool observed{false};
    bool resolved{false};
    RecoveryBasis basis{RecoveryBasis::None};
    bool valid_for(AudioRange output) const noexcept {
        return pcm_bytes(output).has_value() && lba.value >= output.begin.value &&
               lba.value < output.end.value &&
               (!resolved || (observed && (basis == RecoveryBasis::LocalObservations ||
                                           basis == RecoveryBasis::QualifiedEpochs)));
    }
};
struct SuspectRange {
    AudioRange range;
    QualityReason reason;
};
// One terminal suspect interval. Inline storage avoids heap allocation during
// low-memory reporting and travels by value with the result.
class SuspectList {
  public:
    void push_back(SuspectRange value) noexcept {
        value_ = value;
        size_ = 1;
    }
    std::size_t size() const noexcept {
        return size_;
    }
    constexpr std::size_t capacity() const noexcept {
        return 1;
    }
    bool empty() const noexcept {
        return size_ == 0;
    }
    const SuspectRange *begin() const noexcept {
        return &value_;
    }
    const SuspectRange *end() const noexcept {
        return &value_ + size_;
    }
    const SuspectRange &operator[](std::size_t) const noexcept {
        return value_;
    }

  private:
    SuspectRange value_{};
    std::size_t size_{0};
};
enum class DiagnosticAction {
    Observe,
    Recover,
    LowerSpeed,
    Evict,
    RegionCreate,
    RegionMerge,
    RegionSplit,
    RegionRetire,
    HeuristicRemote
};
enum class DiagnosticCause {
    None,
    ReadFailure,
    Alignment,
    Difference,
    MissingEvidence,
    Seam,
    ChunkSubdivision,
    Resolved
};
struct ExtractionDiagnostic {
    DiagnosticAction action{DiagnosticAction::Observe};
    DiagnosticCause cause{DiagnosticCause::None};
    ReadObservation observation{};
    AudioRange logical_target{};
    std::int32_t shift_frames{0};
    bool mapped{false};
    ReadError error{ReadError::None};
    ReadError backend_error{ReadError::None};
    ReadError termination_error{ReadError::None};
    ReadError postcondition_error{ReadError::None};
    std::optional<ReadObservation> backend_observation;
    TransportContext transport{};
    BackendException exception{BackendException::None};
    bool single_sided{false};
    IndependenceEvidence evidence{IndependenceEvidence::Unknown};
    MonotonicDeadline deadline{};
    std::uint32_t maximum_target_attempts{0};
    SpeedRecoveryResponse speed{};
};
class DiagnosticLog {
  public:
    void append(ExtractionDiagnostic record) noexcept {
        if (size_ < records_.size())
            records_[size_++] = record;
        else
            ++dropped_;
    }
    std::size_t size() const noexcept {
        return size_;
    }
    std::uint32_t dropped() const noexcept {
        return dropped_;
    }
    const ExtractionDiagnostic *begin() const noexcept {
        return records_.data();
    }
    const ExtractionDiagnostic *end() const noexcept {
        return records_.data() + size_;
    }

  private:
    std::array<ExtractionDiagnostic, 64> records_{};
    std::size_t size_{0};
    std::uint32_t dropped_{0};
};
struct ExtractionResult {
    AudioRange output_range{};
    Quality quality{Quality::ReadOnly};
    ExternalVerification external_verification{ExternalVerification::NotPerformed};
    ReadError termination{ReadError::None};
    SuspectList suspects;
    DiagnosticLog diagnostics;
    std::uint32_t reads{0};
    std::uint32_t recoveries{0};
    bool alignment_ambiguous{false};
    bool all_compared{false};
    // Monotone track aggregates, independent of window/log retention. Not counts.
    bool cache_qualified_output{true};
    bool observed_conflict{false};
    std::uint32_t heuristic_commands{0};
    std::uint32_t heuristic_sectors{0};
    std::uint32_t heuristic_skipped{0};
    PublicationPolicy publication_policy{PublicationPolicy::AllowLocalConsistency};
    LocalConsistency consistency{LocalConsistency::Unresolved};
    BitPerfect bit_perfect{BitPerfect::Unverified};
    CacheState cache_state{CacheState::Unknown};
    RecoveryBasis recovery_basis{RecoveryBasis::None};
    // Contract only: exact per-position storage and JNI transport belong to task 4.
    // Logical half-open output coordinates; resolved positions must be a subset of observed.
    // Probe-only/out-of-output and unlocalized discrepancies never inflate corrected totals.
};
// Contract classifier only: never grants LocallyConsistent. Stage 5 must supply
// cache-qualified, aligned candidate and seam evidence, not just repeated bytes.
Quality quality_for(ReadError termination, bool has_complete_candidate) noexcept;
bool may_publish(const ExtractionResult &result, PublicationPolicy policy) noexcept;
} // namespace open2352
