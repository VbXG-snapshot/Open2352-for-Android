// SPDX-License-Identifier: Apache-2.0
#pragma once
#include "cache_policy.hpp"
#include <array>
namespace open2352 {
struct PlaybackPolicy {
    // Whole playback read operation, not a per-fragment or per-retry allowance.
    static constexpr std::int64_t transport_operation_ms = 5000;
    bool ready(SectorCount queued) const noexcept {
        return queued.value >= 150 && queued.value <= 300;
    }
    bool accepts_queue(SectorCount queued) const noexcept {
        return queued.value <= 300;
    }
};
struct PlaybackRead {
    ReadResponse response;
    Quality quality{Quality::ReadOnly};
    bool paused{false};
    std::uint32_t additional_reads{0};
    // Playback-only nominal reacquisition; never independent/archival evidence.
    bool position_unverified{false};
};
// Never grants archival consistency. Caller supplies queue exhaustion deadline
// and tracks actual output/underruns. Failed range pauses until explicit reset;
// seek/track/media/lease transitions must reset or destroy this history.
class PlaybackSession {
  public:
    PlaybackSession(AudioRange audio, ReadSession &reader, SharedBudget &budget,
                    const MonotonicClock &clock, const Cancellation &cancellation);
    PlaybackRead read(ReadBackend &backend, AudioRange payload, SectorCount queued,
                      MonotonicDeadline exhaustion);
    ~PlaybackSession();
    PlaybackSession(const PlaybackSession &) = delete;
    PlaybackSession &operator=(const PlaybackSession &) = delete;
    void reset() noexcept;

  private:
    AudioRange audio_;
    ReadSession &reader_;
    SharedBudget &budget_;
    const MonotonicClock &clock_;
    const Cancellation &cancellation_;
    ReadResponse history_;
    std::int32_t history_displacement_{0};
    std::optional<Lba> next_;
    bool paused_{false};
    bool position_unverified_{false};
};
} // namespace open2352
