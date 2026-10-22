// SPDX-License-Identifier: Apache-2.0
#pragma once
#include "session.hpp"
#include <array>
namespace open2352 {
struct ProbeAudioExtent {
    AudioRange audio;
    std::uint32_t track_index;
};
struct ProbeLimits {
    std::uint64_t time_ms{15000};
    std::uint32_t sectors{4096};
    std::uint32_t commands{512};
};
struct ProbeSample {
    Lba lba{};
    std::uint32_t track_index{0};
    std::uint32_t workset_sectors{0}; // zero for A/A
    std::uint64_t elapsed_ms{0};
    std::uint64_t command_sequence{0}; // diagnostic only, never independent evidence
    bool after_workset{false};
};
struct ProbeDiscrepancy {
    Lba lba{};
    std::uint32_t track_index{0};
};
struct CacheProbeResult {
    CacheAssessment assessment;
    std::array<ProbeSample, 24> samples{};
    std::uint32_t sample_count{0};
    std::array<ProbeDiscrepancy, 3> discrepancies{};
    std::uint32_t discrepancy_count{0};
};
// One exclusive worker, synchronous original backend boundary. Extents are frozen
// TOC-confirmed audio, sorted/nonoverlapping, at most 99. Target +/-16 guards
// exclude remote work; remote commands never cross an extent. No sleeps/retries,
// no votes/epochs/qualification. Result retains every diagnosed target position.
// Parent clock/budget/cancellation are borrowed; child limits never reset parent.
CacheProbeResult probe_cache(ReadBackend &backend, DeviceIdentity identity,
                             const ProbeAudioExtent *extents, std::size_t count,
                             SharedBudget &parent, const MonotonicClock &clock,
                             const Cancellation &stop, ProbeLimits limits = {});
} // namespace open2352
