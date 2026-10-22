// SPDX-License-Identifier: Apache-2.0
#include "open2352/result.hpp"

namespace open2352 {
bool may_publish(const ExtractionResult &result, PublicationPolicy policy) noexcept {
    if (result.termination != ReadError::None || result.alignment_ambiguous ||
        !result.suspects.empty())
        return false;
    if (result.quality == Quality::LocallyConsistent)
        return true; // legacy cache-qualified state
    return policy == PublicationPolicy::AllowLocalConsistency &&
           result.quality == Quality::LocalObservationConsistent && result.all_compared &&
           result.reads >= 2;
}
Quality quality_for(ReadError termination, bool has_complete_candidate) noexcept {
    if (termination == ReadError::Cancelled) {
        return Quality::Cancelled;
    }
    if (termination == ReadError::None) {
        return has_complete_candidate ? Quality::ReadOnly : Quality::Unrecoverable;
    }
    if (termination == ReadError::Removed || termination == ReadError::NoMedia ||
        termination == ReadError::UnitAttention || termination == ReadError::StaleIdentity ||
        termination == ReadError::NoAudio || termination == ReadError::Transport ||
        termination == ReadError::Protocol) {
        return Quality::Unrecoverable;
    }
    return has_complete_candidate ? Quality::Uncertain : Quality::Unrecoverable;
}
} // namespace open2352
