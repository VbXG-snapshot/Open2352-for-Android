// SPDX-License-Identifier: Apache-2.0
#pragma once
#include "reader.hpp"

namespace open2352 {
// Stable protocol IDs; never serialize enum declaration order.
enum class PublicationPolicy : std::uint32_t {
    AllowLocalConsistency = 0,
    RequireQualifiedCache = 1
};
inline std::optional<PublicationPolicy> publication_policy_from_wire(std::uint32_t id) noexcept {
    if (id <= 1)
        return static_cast<PublicationPolicy>(id);
    return std::nullopt;
}
struct ExtractionPolicy {
    std::uint32_t maximum_reads{65536};
    std::uint32_t maximum_local_recoveries{1024};
    std::uint32_t maximum_reads_per_sector{8};
    std::uint64_t total_time_ms{3600000};
    std::uint64_t local_recovery_time_ms{30000};
    ByteCount maximum_memory{32ULL * 1024 * 1024};
    StereoFrameCount alignment_window{1176};
    std::uint32_t cancellation_check_frames{4096};
    std::uint32_t maximum_candidates{4};
    // 2..8 TOTAL payload blocks: one complete pending tail plus new payload.
    // One-block configuration returns InvalidPolicy before dispatch.
    std::uint32_t maximum_window_blocks{8};
    PublicationPolicy publication_policy{PublicationPolicy::AllowLocalConsistency};
    ReadError validate() const noexcept;
};
// Single exclusive worker, noncopyable shared ledger. Memory includes caller-owned
// candidates, logs, pending output and the backend response. No deadline resets.
class SharedBudget {
  public:
    SharedBudget(ExtractionPolicy policy, const MonotonicClock &clock);
    SharedBudget(const SharedBudget &) = delete;
    SharedBudget &operator=(const SharedBudget &) = delete;
    ReadError consume_read(const Cancellation &cancellation) noexcept;
    ReadError consume_recovery(const Cancellation &cancellation) noexcept;
    ReadError status(const Cancellation &cancellation) const noexcept;
    bool reserve(ByteCount bytes) noexcept;
    void release(ByteCount bytes) noexcept;
    MonotonicDeadline deadline() const noexcept {
        return deadline_;
    }
    std::uint32_t comparison_interval() const noexcept {
        return policy_.cancellation_check_frames;
    }
    std::uint64_t remaining_ms() const noexcept;
    std::uint32_t remaining_reads() const noexcept {
        return policy_.maximum_reads - reads_;
    }
    std::uint32_t reads() const noexcept {
        return reads_;
    }
    std::uint32_t recoveries() const noexcept {
        return recoveries_;
    }
    ByteCount memory_used() const noexcept {
        return {memory_used_};
    }

  private:
    const ExtractionPolicy policy_;
    const MonotonicClock &clock_;
    MonotonicDeadline deadline_{};
    ReadError validity_{ReadError::None};
    std::uint32_t reads_{0};
    std::uint32_t recoveries_{0};
    std::uint64_t memory_used_{0};
};
} // namespace open2352
