// SPDX-License-Identifier: Apache-2.0
#pragma once
#include "reader.hpp"
namespace open2352 {
struct AlignmentResult {
    ReadError error{ReadError::None};
    bool acceptable{false};
    bool ambiguous{false};
    bool single_sided{false};
    bool overlap_equal{false};
    std::int32_t shift_frames{0};
    std::optional<AudioRange> differences;
};
// Relative whole-frame mapping only: no absolute drive offset correction. No
// allocation, hashing or sample synthesis. Cancellation checked every 4096
// compared frames. Request buffers/ranges must match and payload be contained.
AlignmentResult align_pcm(const std::vector<std::uint8_t> &reference, AudioRange reference_range,
                          const std::vector<std::uint8_t> &candidate, AudioRange candidate_range,
                          AudioRange payload, std::uint32_t window_frames,
                          const Cancellation &cancellation,
                          std::uint32_t cancellation_check_frames = 4096,
                          const MonotonicClock *clock = nullptr,
                          std::optional<MonotonicDeadline> deadline = std::nullopt);
} // namespace open2352
