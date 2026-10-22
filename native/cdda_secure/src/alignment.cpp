// SPDX-License-Identifier: Apache-2.0
#include "open2352/alignment.hpp"
#include <algorithm>
#include <array>
namespace open2352 {
namespace {
constexpr std::int64_t anchor_frames = 256;
struct Comparison {
    const Cancellation &cancellation;
    std::uint32_t interval;
    const MonotonicClock *clock;
    std::optional<MonotonicDeadline> deadline;
    ReadError error{ReadError::None};
    std::uint32_t frames{0};
    bool cancelled{false};
    bool equal(const std::vector<std::uint8_t> &left, std::int64_t l,
               const std::vector<std::uint8_t> &right, std::int64_t r, std::int64_t count) {
        for (std::int64_t i = 0; i < count; ++i) {
            if (++frames == interval) {
                frames = 0;
                const bool expired = clock && deadline && clock->now_ms() >= deadline->milliseconds;
                if (cancellation.requested() || expired) {
                    error = cancellation.requested() ? ReadError::Cancelled : ReadError::Deadline;
                    cancelled = true;
                    return false;
                }
            }
            for (std::int64_t byte = 0; byte < 4; ++byte) {
                if (left[static_cast<std::size_t>((l + i) * 4 + byte)] !=
                    right[static_cast<std::size_t>((r + i) * 4 + byte)]) {
                    return false;
                }
            }
        }
        return true;
    }
};
bool informative(const std::vector<std::uint8_t> &pcm, std::int64_t start) {
    std::array<std::array<std::uint8_t, 4>, 8> values{};
    std::size_t distinct = 0;
    for (std::int64_t i = 0; i < anchor_frames; ++i) {
        std::array<std::uint8_t, 4> frame{};
        std::copy_n(pcm.begin() + (start + i) * 4, 4, frame.begin());
        if (std::find(values.begin(), values.begin() + static_cast<std::ptrdiff_t>(distinct),
                      frame) == values.begin() + static_cast<std::ptrdiff_t>(distinct)) {
            values[distinct++] = frame;
            if (distinct == values.size()) {
                return true;
            }
        }
    }
    return false;
}
} // namespace
AlignmentResult align_pcm(const std::vector<std::uint8_t> &reference, AudioRange ref_range,
                          const std::vector<std::uint8_t> &candidate, AudioRange candidate_range,
                          AudioRange payload, std::uint32_t window,
                          const Cancellation &cancellation, std::uint32_t check_frames,
                          const MonotonicClock *clock, std::optional<MonotonicDeadline> deadline) {
    AlignmentResult result;
    if (cancellation.requested()) {
        result.error = ReadError::Cancelled;
        return result;
    }
    if (check_frames == 0 || check_frames > 4096) {
        result.error = ReadError::InvalidPolicy;
        return result;
    }
    const auto ref_bytes = pcm_bytes(ref_range);
    const auto candidate_bytes = pcm_bytes(candidate_range);
    if (!ref_bytes || !candidate_bytes || !contains(ref_range, payload) ||
        !contains(candidate_range, payload) || ref_bytes->value != reference.size() ||
        candidate_bytes->value != candidate.size() || window == 0 || window > 1176 ||
        ref_range.end.value - ref_range.begin.value > 4096 ||
        candidate_range.end.value - candidate_range.begin.value > 4096) {
        result.error = ReadError::InvalidRange;
        return result;
    }
    const auto first = (payload.begin.value - ref_range.begin.value) * 588;
    const auto last = (payload.end.value - ref_range.begin.value) * 588;
    const auto ref_frames = static_cast<std::int64_t>(reference.size() / 4);
    const auto candidate_frames = static_cast<std::int64_t>(candidate.size() / 4);
    const auto origin = (ref_range.begin.value - candidate_range.begin.value) * 588;
    const std::int64_t anchors[]{first - 512, first - 256, last, last + 256};
    Comparison compare{cancellation, check_frames, clock, deadline};
    std::array<int, 2> supported{};
    std::optional<std::int32_t> displacement;
    bool contradiction = false;
    for (std::size_t side = 0; side < 4; ++side) {
        const auto anchor = anchors[side];
        if (anchor < 0 || anchor + anchor_frames > ref_frames || !informative(reference, anchor)) {
            continue;
        }
        std::uint32_t matches = 0;
        std::int32_t found = 0;
        for (std::int32_t shift = -static_cast<std::int32_t>(window);
             shift <= static_cast<std::int32_t>(window); ++shift) {
            const auto mapped = anchor + origin + shift;
            if (mapped >= 0 && mapped + anchor_frames <= candidate_frames &&
                compare.equal(reference, anchor, candidate, mapped, anchor_frames)) {
                ++matches;
                found = shift;
            }
            if (compare.cancelled) {
                result.error = compare.error;
                return result;
            }
        }
        if (matches == 1) {
            ++supported[side / 2];
            if (displacement && *displacement != found) {
                contradiction = true;
            }
            displacement = found;
        }
    }
    if (contradiction) {
        return result;
    }
    const bool left_available = first >= 512;
    const bool right_available = ref_frames - last >= 512;
    result.single_sided = !left_available || !right_available;
    const bool anchored =
        displacement &&
        ((left_available && right_available && supported[0] >= 1 && supported[1] >= 1) ||
         (!left_available && supported[1] == 2) || (!right_available && supported[0] == 2));
    if (anchored) {
        result.shift_frames = *displacement;
        const auto mapped = first + origin + *displacement;
        result.acceptable = mapped >= 0 && last + origin + *displacement <= candidate_frames;
    } else {
        // Low-information anchors cannot establish position. Instead enumerate
        // every bounded mapping against the SAME complete common interval,
        // including the payload and all guards available at every shift.
        // Only exact full-content mappings survive; all survivors therefore
        // produce identical payload bytes. Never select a best/partial match.
        const auto minimum_shift = std::max<std::int64_t>(
            -static_cast<std::int64_t>(window), -first - origin);
        const auto maximum_shift = std::min<std::int64_t>(
            window, candidate_frames - last - origin);
        if (minimum_shift > maximum_shift)
            return result;
        const auto mapping_count = static_cast<std::uint32_t>(maximum_shift - minimum_shift + 1);
        const auto common_begin = std::max<std::int64_t>(0, -origin - minimum_shift);
        const auto common_end = std::min(ref_frames, candidate_frames - origin - maximum_shift);
        if (common_begin > first || common_end < last)
            return result;
        // Prove constant-content equivalence once over the reference and the
        // union of every candidate mapping, instead of rescanning it per shift.
        bool constant = !displacement;
        for (auto frame = common_begin; constant && frame < common_end; ++frame)
            constant = compare.equal(reference, common_begin, reference, frame, 1);
        const auto union_begin = common_begin + origin + minimum_shift;
        const auto union_end = common_end + origin + maximum_shift;
        for (auto frame = union_begin; constant && frame < union_end; ++frame)
            constant = compare.equal(reference, common_begin, candidate, frame, 1);
        if (compare.cancelled) {
            result.error = compare.error;
            return result;
        }
        if (constant)
            result.shift_frames = static_cast<std::int32_t>(
                std::max(minimum_shift, std::min<std::int64_t>(0, maximum_shift)));
        std::uint32_t mappings = constant ? mapping_count : 0;
        for (auto shift = static_cast<std::int32_t>(minimum_shift);
             !constant && shift <= static_cast<std::int32_t>(maximum_shift); ++shift) {
            const bool equal = compare.equal(reference, common_begin, candidate,
                common_begin + origin + shift, common_end - common_begin);
            if (compare.cancelled) {
                result.error = compare.error;
                return result;
            }
            if (!equal || (displacement && shift != *displacement))
                continue;
            if (mappings == 0 || shift == 0)
                result.shift_frames = shift;
            ++mappings;
        }
        // A unique full-content mapping establishes position. Preserve the
        // strict constant-content exception only if EVERY shift agrees;
        // sparse periodic matches do not establish a trustworthy position.
        result.acceptable = mappings == 1 || mappings == mapping_count;
        result.ambiguous = mappings > 1 && mappings == mapping_count;
    }
    if (result.acceptable) {
        const auto offset = origin + result.shift_frames;
        const auto overlap_begin = std::max<std::int64_t>(0, -offset);
        const auto overlap_end = std::min(ref_frames, candidate_frames - offset);
        result.overlap_equal = true;
        std::optional<std::int64_t> first_difference;
        std::int64_t last_difference = 0;
        for (auto frame = overlap_begin; frame < overlap_end; ++frame) {
            if (!compare.equal(reference, frame, candidate, frame + offset, 1)) {
                result.overlap_equal = false;
                if (!first_difference)
                    first_difference = frame;
                last_difference = frame;
            }
            if (compare.cancelled)
                break;
        }
        if (first_difference) {
            const auto begin_sector = ref_range.begin.value + *first_difference / 588;
            const auto end_sector = ref_range.begin.value + last_difference / 588 + 1;
            result.differences = AudioRange{{std::max(ref_range.begin.value, begin_sector - 1)},
                                            {std::min(ref_range.end.value, end_sector + 1)}};
        }
        if (compare.cancelled) {
            result.error = compare.error;
            result.acceptable = false;
        }
    }
    return result;
}
} // namespace open2352
