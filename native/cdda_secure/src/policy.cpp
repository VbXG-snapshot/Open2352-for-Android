// SPDX-License-Identifier: Apache-2.0
#include "open2352/policy.hpp"
#include <limits>

namespace open2352 {
ReadError ExtractionPolicy::validate() const noexcept {
    if (!publication_policy_from_wire(static_cast<std::uint32_t>(publication_policy)) ||
        maximum_reads == 0 || maximum_reads > 65536 || maximum_local_recoveries == 0 ||
        maximum_local_recoveries > 1024 || maximum_reads_per_sector == 0 ||
        maximum_reads_per_sector > 8 || total_time_ms == 0 || total_time_ms > 3600000 ||
        local_recovery_time_ms == 0 || local_recovery_time_ms > 30000 ||
        local_recovery_time_ms > total_time_ms || maximum_memory.value < bytes_per_sector ||
        maximum_memory.value > 32ULL * 1024 * 1024 || alignment_window.value == 0 ||
        alignment_window.value > 1176 || cancellation_check_frames == 0 ||
        cancellation_check_frames > 4096 || maximum_candidates == 0 || maximum_candidates > 4 ||
        maximum_window_blocks < 2 || maximum_window_blocks > 8) {
        return ReadError::InvalidPolicy;
    }
    return ReadError::None;
}
SharedBudget::SharedBudget(ExtractionPolicy policy, const MonotonicClock &clock)
    : policy_(policy), clock_(clock), validity_(policy.validate()) {
    const auto now = clock_.now_ms();
    if (now < 0 || policy.total_time_ms >
                       static_cast<std::uint64_t>(std::numeric_limits<std::int64_t>::max() - now)) {
        validity_ = ReadError::InvalidPolicy;
    } else {
        deadline_.milliseconds = now + static_cast<std::int64_t>(policy.total_time_ms);
    }
}
ReadError SharedBudget::status(const Cancellation &cancellation) const noexcept {
    if (cancellation.requested()) {
        return ReadError::Cancelled;
    }
    if (validity_ != ReadError::None) {
        return validity_;
    }
    if (clock_.now_ms() >= deadline_.milliseconds) {
        return ReadError::Deadline;
    }
    return ReadError::None;
}
ReadError SharedBudget::consume_read(const Cancellation &cancellation) noexcept {
    const auto state = status(cancellation);
    if (state != ReadError::None) {
        return state;
    }
    if (reads_ >= policy_.maximum_reads) {
        return ReadError::ReadLimit;
    }
    ++reads_;
    return ReadError::None;
}
ReadError SharedBudget::consume_recovery(const Cancellation &cancellation) noexcept {
    const auto state = status(cancellation);
    if (state != ReadError::None) {
        return state;
    }
    if (recoveries_ >= policy_.maximum_local_recoveries) {
        return ReadError::RecoveryLimit;
    }
    ++recoveries_;
    return ReadError::None;
}
bool SharedBudget::reserve(ByteCount bytes) noexcept {
    if (validity_ != ReadError::None || bytes.value > policy_.maximum_memory.value - memory_used_) {
        return false;
    }
    memory_used_ += bytes.value;
    return true;
}
void SharedBudget::release(ByteCount bytes) noexcept {
#ifdef OPEN2352_RELEASE_CHECKPOINT
    OPEN2352_RELEASE_CHECKPOINT(bytes);
#endif
    // A mismatched release poisons the ledger instead of silently resetting it.
    if (bytes.value > memory_used_) {
        validity_ = ReadError::MemoryLimit;
        return;
    }
    memory_used_ -= bytes.value;
}
std::uint64_t SharedBudget::remaining_ms() const noexcept {
    const auto now = clock_.now_ms();
    if (validity_ != ReadError::None || now < 0 || now >= deadline_.milliseconds) {
        return 0;
    }
    return static_cast<std::uint64_t>(deadline_.milliseconds - now);
}
} // namespace open2352
