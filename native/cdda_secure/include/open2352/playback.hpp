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
// Diagnostic snapshot of one read attempt; observational only, never consulted.
struct PlaybackAttemptDiagnostic {
    std::int32_t error{-1};
    bool aligned{false}, acceptable{false}, ambiguous{false}, single_sided{false};
    bool overlap_equal{false}, differences{false}, silent_candidate{false};
    std::int32_t shift_frames{0};
    std::int64_t displacement{0}, mapped{0}, pcm_bytes{0}, publish{0};
    // Actual guarded request of this attempt (0 nominal, 1 widened, 2 previous-block).
    std::int64_t request_begin{0}, request_end{0};
    std::int32_t layout{0};
};
struct PlaybackDiagnostic {
    std::int64_t audio_begin{0}, audio_end{0}, payload_begin{0}, payload_end{0};
    std::int64_t request_begin{0}, request_end{0}, history_begin{-1}, history_end{-1};
    std::int64_t history_displacement{0};
    std::uint32_t attempts{0};
    std::array<PlaybackAttemptDiagnostic, 3> attempt{};
};
struct PlaybackRead {
    PlaybackDiagnostic diagnostic;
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
