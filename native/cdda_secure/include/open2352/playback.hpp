// SPDX-License-Identifier: Apache-2.0
#pragma once
#include "cache_policy.hpp"
#include <array>
namespace open2352 {
struct PlaybackPolicy {
    // Whole playback read operation, not a per-fragment or per-retry allowance.
    static constexpr std::int64_t transport_operation_ms = 5000;
    // At the audio range end no right guard exists, so frames displaced past the
    // boundary are unreadable. At most this many trailing frames may be omitted
    // (never filled); a larger shortfall pauses like any other failed seam.
    static constexpr std::int64_t maximum_tail_shortfall_frames = 588;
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
    // Trailing frames omitted from a final block; pcm is shorter by this * 4 bytes.
    std::uint32_t tail_shortfall_frames{0};
    // No unique seam mapping after widened/previous-block rereads: published at
    // the previous displacement instead of pausing. Always position_unverified.
    bool alignment_fallback{false};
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
    // Previous block was published by alignment fallback; a further pure alignment
    // failure falls back immediately instead of spending rereads on every block.
    bool fallback_active_{false};
};
} // namespace open2352
