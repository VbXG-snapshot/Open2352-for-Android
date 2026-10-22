// SPDX-License-Identifier: Apache-2.0
#include "open2352/cache_probe.hpp"
#include "open2352/cache_policy.hpp"
#include <algorithm>
namespace open2352 {
CacheProbeResult probe_cache(ReadBackend &backend, DeviceIdentity identity,
                             const ProbeAudioExtent *extents, std::size_t count,
                             SharedBudget &parent, const MonotonicClock &clock,
                             const Cancellation &stop, ProbeLimits limits) {
    CacheProbeResult result;
    auto &assessment = result.assessment;
    assessment.identity = identity;
    assessment.method_version = 1;
    assessment.execution = ProbeExecution::Completed;
    const auto started = clock.now_ms();
    limits.time_ms = std::min<std::uint64_t>(limits.time_ms, 15000);
    limits.sectors = std::min<std::uint32_t>(limits.sectors, 4096);
    limits.commands = std::min<std::uint32_t>(limits.commands, 512);
    const auto duration = std::min(limits.time_ms, parent.remaining_ms());
    const MonotonicDeadline deadline{started + static_cast<std::int64_t>(duration)};
    auto finish = [&]() {
        assessment.consumed.elapsed_ms =
            static_cast<std::uint64_t>(std::max<std::int64_t>(0, clock.now_ms() - started));
        assessment.clues.timing_samples = result.sample_count;
        assessment.clues.discrepant_targets = result.discrepancy_count;
        assessment.clues.matching_pcm = result.sample_count >= 2 && result.discrepancy_count == 0;
        return result;
    };
    auto terminate = [&](ReadError error) {
        assessment.termination = error;
        assessment.execution =
            error == ReadError::Cancelled ? ProbeExecution::Cancelled
            : (error == ReadError::Deadline || error == ReadError::ReadLimit ||
               error == ReadError::MemoryLimit || error == ReadError::ShortRead ||
               error == ReadError::Timeout || error == ReadError::Medium)
                ? ProbeExecution::Incomplete
                : ProbeExecution::Failed;
    };
    if (!extents || count == 0 || count > 99 || backend.maximum_sectors().value == 0) {
        terminate(ReadError::InvalidRange);
        return finish();
    }
    std::uint64_t total = 0;
    for (std::size_t i = 0; i < count; ++i) {
        if (!pcm_bytes(extents[i].audio) ||
            (i && extents[i - 1].audio.end.value > extents[i].audio.begin.value)) {
            terminate(ReadError::InvalidRange);
            return finish();
        }
        total +=
            static_cast<std::uint64_t>(extents[i].audio.end.value - extents[i].audio.begin.value);
    }
    struct Target {
        Lba lba;
        std::size_t extent;
    };
    std::array<Target, 3> targets{};
    std::uint32_t target_count = 0;
    for (std::uint32_t t = 0; t < std::min<std::uint64_t>(3, total); ++t) {
        auto offset = std::min<std::uint64_t>(3, total) == 1
                          ? 0
                          : (total - 1) * t / (std::min<std::uint64_t>(3, total) - 1);
        for (std::size_t i = 0; i < count; ++i) {
            const auto length = static_cast<std::uint64_t>(extents[i].audio.end.value -
                                                           extents[i].audio.begin.value);
            if (offset < length) {
                targets[target_count++] = {
                    {extents[i].audio.begin.value + static_cast<std::int64_t>(offset)}, i};
                break;
            }
            offset -= length;
        }
    }
    auto dispatch = [&](std::size_t extent, AudioRange range) {
        ReadResponse response;
        const auto sectors = static_cast<std::uint32_t>(range.end.value - range.begin.value);
        auto state = parent.status(stop);
        // Stop between commands, not in the middle of a USB BOT data stage.
        // The observed drive needs up to ~1s for a seek; do not dispatch a new
        // optional probe command with only a few milliseconds of child budget.
        if (state == ReadError::None && (deadline.milliseconds - clock.now_ms() < 1500))
            state = ReadError::Deadline;
        if (state == ReadError::None &&
            (assessment.consumed.commands >= limits.commands || parent.remaining_reads() == 0))
            state = ReadError::ReadLimit;
        if (state == ReadError::None &&
            sectors > limits.sectors - assessment.consumed.sectors.value)
            state = ReadError::ReadLimit;
        if (state != ReadError::None) {
            response.error = state;
            terminate(state);
            return response;
        }
        ReadSession reader(identity, extents[extent].audio, parent, stop);
        response = reader.read_once(backend, range, 0, 0, deadline);
        if (response.dispatched) {
            ++assessment.consumed.commands;
            assessment.consumed.sectors.value += sectors;
        }
        if (response.error != ReadError::None) {
            // A child deadline must not hide fatal transport/media provenance.
            const auto cause = response.postcondition_error != ReadError::None
                                   ? response.postcondition_error
                                   : response.backend_error;
            if (cause == ReadError::Transport || cause == ReadError::Protocol ||
                cause == ReadError::UnitAttention || cause == ReadError::NoMedia ||
                cause == ReadError::Removed || cause == ReadError::StaleIdentity ||
                cause == ReadError::MalformedResponse)
                terminate(cause);
            else
                terminate(response.error);
        }
        return response;
    };
    for (std::uint32_t t = 0; t < target_count; ++t) {
        const auto target = targets[t];
        const AudioRange a{target.lba, {target.lba.value + 1}};
        bool discrepant = false;
        // One target's fixed complete-sector reference, charged for its whole lifetime.
        if (!parent.reserve({bytes_per_sector})) {
            terminate(ReadError::MemoryLimit);
            return finish();
        }
        struct Reference {
            SharedBudget &budget;
            std::array<std::uint8_t, bytes_per_sector> pcm{};
            bool initialized{false};
            ~Reference() {
                budget.release({bytes_per_sector});
            }
        } reference{parent};
        auto sample = [&](const ReadResponse &response, std::uint32_t workset, bool after) {
            if (response.error != ReadError::None)
                return;
            if (!reference.initialized) {
                std::copy(response.pcm.begin(), response.pcm.end(), reference.pcm.begin());
                reference.initialized = true;
            } else if (!std::equal(reference.pcm.begin(), reference.pcm.end(),
                                   response.pcm.begin())) {
                discrepant = true;
            }
            result.samples[result.sample_count++] = {target.lba,
                                                     extents[target.extent].track_index,
                                                     workset,
                                                     response.observation.elapsed_ms,
                                                     response.observation.sequence,
                                                     after};
        };
        auto compare_pair = [&](std::uint32_t workset, bool remote) {
            auto first = dispatch(target.extent, a);
            sample(first, workset, false);
            if (first.error != ReadError::None)
                return false;
            bool remote_ok = true;
            if (remote) {
                std::uint32_t left = workset;
                for (std::size_t i = 0; i < count && left; ++i) {
                    auto position = extents[i].audio.begin.value;
                    while (position < extents[i].audio.end.value && left) {
                        auto end = extents[i].audio.end.value;
                        for (std::uint32_t other = 0; other < target_count; ++other) {
                            const auto low =
                                std::max<std::int64_t>(0, targets[other].lba.value - 16);
                            const auto high = targets[other].lba.value + 17;
                            if (position >= low && position < high) {
                                position = high;
                                end = position;
                                break;
                            }
                            if (position < low)
                                end = std::min(end, low);
                        }
                        if (end <= position)
                            continue;
                        const auto size = static_cast<std::uint32_t>(std::min<std::int64_t>(
                            end - position, std::min({left, backend.maximum_sectors().value, 16U})));
                        auto response = dispatch(i, {{position}, {position + size}});
                        destroy_pcm(response, parent);
                        if (response.error != ReadError::None) {
                            remote_ok = false;
                            break;
                        }
                        position += size;
                        left -= size;
                    }
                    if (!remote_ok)
                        break;
                }
            }
            if (!remote_ok) {
                destroy_pcm(first, parent);
                return false;
            }
            auto second = dispatch(target.extent, a);
            sample(second, workset, remote);
            if (second.error == ReadError::None && first.pcm != second.pcm)
                discrepant = true;
            const bool ok = second.error == ReadError::None;
            destroy_pcm(second, parent);
            destroy_pcm(first, parent);
            return ok;
        };
        bool ok = compare_pair(0, false);
        for (auto workset : {32U, 128U, 512U}) {
            if (!ok)
                break;
            std::uint64_t available = total;
            // Compute exact union of target guards within each legal extent.
            for (std::size_t i = 0; i < count; ++i) {
                auto covered_end = extents[i].audio.begin.value;
                for (std::uint32_t other = 0; other < target_count; ++other) {
                    const auto low =
                        std::max(extents[i].audio.begin.value, targets[other].lba.value - 16);
                    const auto high =
                        std::min(extents[i].audio.end.value, targets[other].lba.value + 17);
                    if (high > std::max(low, covered_end)) {
                        available -= static_cast<std::uint64_t>(high - std::max(low, covered_end));
                        covered_end = high;
                    }
                }
            }
            if (available < workset) {
                ++assessment.clues.skipped_targets;
                continue;
            }
            assessment.suggested_strategy = CacheStrategy::HeuristicRemoteRead;
            ok = compare_pair(workset, true);
        }
        if (discrepant)
            result.discrepancies[result.discrepancy_count++] = {target.lba,
                                                                extents[target.extent].track_index};
        if (!ok)
            return finish();
    }
    return finish();
}
} // namespace open2352
