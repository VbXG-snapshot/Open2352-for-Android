// SPDX-License-Identifier: Apache-2.0
#include "open2352/playback.hpp"
#include "open2352/alignment.hpp"
#include <algorithm>
#include <limits>
namespace open2352 {
PlaybackSession::PlaybackSession(AudioRange audio, ReadSession &reader, SharedBudget &budget,
                                 const MonotonicClock &clock, const Cancellation &cancellation)
    : audio_(audio), reader_(reader), budget_(budget), clock_(clock), cancellation_(cancellation) {}
PlaybackSession::~PlaybackSession() {
    reset();
}
void PlaybackSession::reset() noexcept {
    next_.reset();
    paused_ = false;
    destroy_pcm(history_, budget_);
    history_displacement_ = 0;
    position_unverified_ = false;
    fallback_active_ = false;
}
PlaybackRead PlaybackSession::read(ReadBackend &backend, AudioRange payload, SectorCount queued,
                                   MonotonicDeadline exhaustion) {
    PlaybackRead result;
    const ByteCount scratch{32768};
    if (!budget_.reserve(scratch)) {
        result.paused = paused_ = true;
        result.response.error = ReadError::MemoryLimit;
        return result;
    }
    struct ScratchGuard {
        SharedBudget &budget;
        ByteCount charge;
        ~ScratchGuard() {
            budget.release(charge);
        }
    } scratch_guard{budget_, scratch};
    if (paused_) {
        result.paused = true;
        result.response.error = ReadError::RecoveryLimit;
        return result;
    }
    if (!contains(audio_, payload) || !PlaybackPolicy{}.accepts_queue(queued)) {
        result.response.error = ReadError::InvalidRange;
        result.paused = paused_ = true;
        return result;
    }
    if (next_ && next_->value != payload.begin.value)
        reset();
    // Retry layouts mirror extraction's alignment-failure escalation:
    // 0 nominal (4/4 guards, +-588), 1 widened (8/8 guards, +-1176),
    // 2 previous-block reread: one contiguous command spanning most of the previous
    // payload, so the seam overlaps louder, informative audio before a quiet tail.
    const auto layout_request = [&](std::int32_t layout) {
        const std::int64_t before = layout == 0 ? 4 : layout == 1 ? 8 : 12;
        const std::int64_t after = layout == 1 ? 8 : 4;
        AudioRange range{{std::max(audio_.begin.value, payload.begin.value - before)},
                         {std::min(audio_.end.value, payload.end.value + after)}};
        const auto cap = static_cast<std::int64_t>(backend.maximum_sectors().value);
        while (range.end.value - range.begin.value > cap) {
            if (range.end.value > payload.end.value &&
                range.end.value - payload.end.value >= payload.begin.value - range.begin.value)
                --range.end.value;
            else if (range.begin.value < payload.begin.value)
                ++range.begin.value;
            else
                break;
        }
        return range;
    };
    AudioRange request = layout_request(0);
    std::int32_t layout = 0;
    const auto bytes = *pcm_bytes(payload);
    const auto recovery_deadline =
        exhaustion.milliseconds >= 100 ? exhaustion.milliseconds - 100 : 0;
    // One logical operation owns this deadline; retries must never refresh it.
    const auto started = clock_.now_ms();
    // A reset with an empty queue is acquiring audio, not feeding a running
    // stream. Allow a bounded seek/spin-up command without adding any retries.
    const std::int64_t acquisition_ms = !next_ && queued.value == 0 ? 5000 : 1000;
    const auto startup_deadline =
        started > std::numeric_limits<std::int64_t>::max() - acquisition_ms
            ? std::numeric_limits<std::int64_t>::max()
            : started + acquisition_ms;
    // Once buffered, use the actual starvation boundary rather than an unrelated
    // one-second cap. Keep 100ms for publication; retries share this same deadline.
    const auto operation_deadline = std::max(startup_deadline, recovery_deadline);
    // Playback starvation must not abandon an otherwise progressing BOT transaction.
    // This fixed operation budget is never renewed by fragmented I/O or retries.
    const auto transport_deadline =
        started > std::numeric_limits<std::int64_t>::max() - PlaybackPolicy::transport_operation_ms
            ? std::numeric_limits<std::int64_t>::max()
            : started + PlaybackPolicy::transport_operation_ms;
    auto &diag = result.diagnostic;
    diag.audio_begin = audio_.begin.value;
    diag.audio_end = audio_.end.value;
    diag.payload_begin = payload.begin.value;
    diag.payload_end = payload.end.value;
    diag.request_begin = request.begin.value;
    diag.request_end = request.end.value;
    if (next_) {
        diag.history_begin = history_.observation.requested_range.begin.value;
        diag.history_end = history_.observation.requested_range.end.value;
    }
    diag.history_displacement = history_displacement_;
    ReadResponse silent_candidate;
    struct CandidateGuard {
        ReadResponse &response;
        SharedBudget &budget;
        ~CandidateGuard() { destroy_pcm(response, budget); }
    } candidate_guard{silent_candidate, budget_};
    // Latest complete response whose only defect was a missing unique seam mapping.
    ReadResponse fallback_candidate;
    AudioRange fallback_request = request;
    CandidateGuard fallback_guard{fallback_candidate, budget_};
    bool widen_next = false;
    bool nominal_recovery_allowed = true;
    for (std::uint32_t attempt = 0; attempt < 3; ++attempt) {
        if (attempt != 0) {
            // Already playing through an unanchorable stretch: do not spend rereads
            // on every block of a long quiet tail; publish it unverified at once.
            if (fallback_active_ && !fallback_candidate.pcm.empty())
                break;
            if (queued.value == 0 || clock_.now_ms() >= recovery_deadline)
                break;
            const auto status = budget_.consume_recovery(cancellation_);
            if (status != ReadError::None) {
                result.response.error = status;
                break;
            }
            ++result.additional_reads;
            // Escalate only after a pure alignment failure; media/short/timeout
            // retries keep the layout. A retained silent candidate must be
            // confirmed with the identical layout.
            if (widen_next && silent_candidate.pcm.empty() && layout < 2)
                request = layout_request(++layout);
        }
        widen_next = false;
        const auto first =
            static_cast<std::size_t>(payload.begin.value - request.begin.value) * bytes_per_sector;
        const std::uint32_t window = layout == 0 ? 588 : 1176;
        const MonotonicDeadline deadline{
            std::min({budget_.deadline().milliseconds, operation_deadline,
                      attempt == 0 ? operation_deadline : recovery_deadline})};
        const auto publication_status = [&]() {
            const auto status = budget_.status(cancellation_);
            return status != ReadError::None                  ? status
                   : clock_.now_ms() >= deadline.milliseconds ? ReadError::Deadline
                                                              : ReadError::None;
        };
        const MonotonicDeadline command_deadline{
            std::min(budget_.deadline().milliseconds, transport_deadline)};
        result.response = reader_.read_once(backend, request, attempt, 0, command_deadline);
        auto &attempt_diag = diag.attempt[attempt];
        diag.attempts = attempt + 1;
        attempt_diag.request_begin = request.begin.value;
        attempt_diag.request_end = request.end.value;
        attempt_diag.layout = layout;
        attempt_diag.error = static_cast<std::int32_t>(result.response.error);
        attempt_diag.pcm_bytes = static_cast<std::int64_t>(result.response.pcm.size());
        attempt_diag.silent_candidate = !silent_candidate.pcm.empty();
        if (result.response.error == ReadError::None) {
            const auto status = publication_status();
            if (status != ReadError::None) {
                destroy_pcm(result.response, budget_);
                result.response.error = status;
                break;
            }
        }
        bool confirmed_nominal = false;
        if (!silent_candidate.pcm.empty()) {
            if (result.response.error != ReadError::None)
                break;
            bool equal = silent_candidate.pcm.size() == result.response.pcm.size();
            for (std::size_t i = 0; equal && i < result.response.pcm.size(); ++i) {
                if (i % (4 * budget_.comparison_interval()) == 0) {
                    const auto status = publication_status();
                    if (status != ReadError::None) {
                        result.response.error = status;
                        equal = false;
                        break;
                    }
                }
                equal = silent_candidate.pcm[i] == result.response.pcm[i];
            }
            if (!equal) {
                if (result.response.error == ReadError::None)
                    result.response.error = ReadError::Protocol;
                destroy_pcm(result.response, budget_);
                break; // A disagreement cannot be outvoted by a later reread.
            }
            confirmed_nominal = true;
            destroy_pcm(silent_candidate, budget_);
        }
        bool retain_silent_candidate = false;
        bool seam_matches = result.response.error == ReadError::None;
        std::int32_t displacement = 0;
        if (seam_matches && next_) {
            const auto old_range = history_.observation.requested_range;
            const AudioRange overlap{{std::max(old_range.begin.value, request.begin.value)},
                                     {std::min(old_range.end.value, request.end.value)}};
            const AudioRange anchor_payload{{overlap.begin.value + 2}, {overlap.end.value - 2}};
            const auto aligned =
                align_pcm(history_.pcm, old_range, result.response.pcm, request, anchor_payload,
                          window, cancellation_, budget_.comparison_interval(), &clock_, deadline);
            displacement = aligned.shift_frames + history_displacement_;
            seam_matches = aligned.acceptable && aligned.overlap_equal;
            attempt_diag.aligned = true;
            attempt_diag.acceptable = aligned.acceptable;
            attempt_diag.ambiguous = aligned.ambiguous;
            attempt_diag.single_sided = aligned.single_sided;
            attempt_diag.overlap_equal = aligned.overlap_equal;
            attempt_diag.differences = aligned.differences.has_value();
            attempt_diag.shift_frames = aligned.shift_frames;
            if (aligned.error != ReadError::None)
                result.response.error = aligned.error;
            if (!seam_matches && nominal_recovery_allowed && aligned.error == ReadError::None &&
                !aligned.acceptable && !aligned.differences && !aligned.single_sided) {
                const auto old_first = (overlap.begin.value - old_range.begin.value) * bytes_per_sector;
                const auto new_first = (overlap.begin.value - request.begin.value) * bytes_per_sector;
                const auto count = (overlap.end.value - overlap.begin.value) * bytes_per_sector;
                // The end of the ACTUAL previously published mapped payload must
                // be strictly inside the proved zero interval, not merely its LBA.
                const auto boundary = (payload.begin.value - old_range.begin.value) * bytes_per_sector +
                                      history_displacement_ * 4LL;
                bool zero = count > 0 && old_first >= 0 && new_first >= 0 &&
                    boundary > old_first && boundary < old_first + count &&
                    static_cast<std::uint64_t>(old_first + count) <= history_.pcm.size() &&
                    static_cast<std::uint64_t>(new_first + count) <= result.response.pcm.size();
                for (std::int64_t i = 0; zero && i < count; ++i) {
                    if (i % (4 * budget_.comparison_interval()) == 0) {
                        const auto status = publication_status();
                        if (status != ReadError::None) {
                            result.response.error = status;
                            zero = false;
                            break;
                        }
                    }
                    zero = history_.pcm[static_cast<std::size_t>(old_first + i)] == 0 &&
                           result.response.pcm[static_cast<std::size_t>(new_first + i)] == 0;
                }
                retain_silent_candidate = zero;
                if (zero && confirmed_nominal) {
                    seam_matches = true;
                    displacement = 0; // Explicitly abandon old origin, without claiming position.
                }
            }
            if (!seam_matches && !retain_silent_candidate)
                nominal_recovery_allowed = false;
            // Complete response, no read/compare error, simply no provable unique
            // mapping (typical for fade-outs): keep the newest one as a fallback.
            if (!seam_matches && !retain_silent_candidate &&
                result.response.error == ReadError::None && !aligned.acceptable) {
                widen_next = true;
                destroy_pcm(fallback_candidate, budget_);
                fallback_candidate = std::move(result.response);
                fallback_request = request;
                result.response = {};
                result.response.error = ReadError::Protocol;
                continue;
            }
        }
        const auto mapped = static_cast<std::int64_t>(first) + displacement * 4LL;
        auto publish = static_cast<std::int64_t>(bytes.value);
        if (seam_matches && mapped >= 0) {
            const auto available =
                static_cast<std::int64_t>(result.response.pcm.size()) - mapped;
            // Only the true audio range end lacks a right guard; elsewhere a short
            // mapping still means an unproven position.
            if (available < publish && payload.end.value == audio_.end.value && available > 0 &&
                publish - available <= PlaybackPolicy::maximum_tail_shortfall_frames * 4)
                publish = available;
        }
        attempt_diag.displacement = displacement;
        attempt_diag.mapped = mapped;
        attempt_diag.publish = publish;
        seam_matches = seam_matches && mapped >= 0 &&
                       static_cast<std::uint64_t>(mapped + publish) <= result.response.pcm.size();
        if (seam_matches) {
            const auto charge = result.response.memory_charge;
            if (!budget_.reserve(charge)) {
                destroy_pcm(result.response, budget_);
                result.response.error = ReadError::MemoryLimit;
                break;
            }
            ReadResponse saved;
            try {
                saved.pcm = result.response.pcm;
#ifdef OPEN2352_COPY_CHECKPOINT
                OPEN2352_COPY_CHECKPOINT(saved, budget_);
#endif
            } catch (...) {
                std::vector<std::uint8_t>().swap(saved.pcm);
                budget_.release(charge);
                destroy_pcm(result.response, budget_);
                result.response.error = ReadError::MemoryLimit;
                break;
            }
            saved.memory_charge = charge;
            saved.observation = result.response.observation;
            auto &pcm = result.response.pcm;
            std::move(pcm.begin() + mapped,
                      pcm.begin() + mapped + static_cast<std::ptrdiff_t>(publish), pcm.begin());
            pcm.resize(static_cast<std::size_t>(publish));
            result.tail_shortfall_frames =
                static_cast<std::uint32_t>((static_cast<std::int64_t>(bytes.value) - publish) / 4);
            const auto status = publication_status();
            if (status != ReadError::None) {
                destroy_pcm(saved, budget_);
                destroy_pcm(result.response, budget_);
                result.response.error = status;
                break;
            }
            destroy_pcm(history_, budget_);
            history_ = std::move(saved);
            history_displacement_ = displacement;
            next_ = payload.end;
            fallback_active_ = false;
            position_unverified_ = position_unverified_ || confirmed_nominal;
            result.position_unverified = position_unverified_;
            return result;
        }
        if (retain_silent_candidate && result.response.error == ReadError::None) {
            silent_candidate = std::move(result.response);
            result.response = {};
            result.response.error = ReadError::Protocol;
            continue;
        }
        const auto error = result.response.error;
        destroy_pcm(result.response, budget_);
        if (error != ReadError::None && error != ReadError::Medium &&
            error != ReadError::ShortRead && error != ReadError::Timeout)
            break;
        if (error == ReadError::None)
            result.response.error = ReadError::Protocol;
    }
    // Approved playback policy: an unanchorable seam (no unique mapping even after
    // widened and previous-block rereads) keeps playing at the previous mapping,
    // marked unverified, rather than pausing. Never used by extraction.
    const auto exit_error = result.response.error;
    const bool soft_exit = exit_error == ReadError::None || exit_error == ReadError::Protocol ||
                           exit_error == ReadError::Medium || exit_error == ReadError::ShortRead ||
                           exit_error == ReadError::Timeout || exit_error == ReadError::RecoveryLimit;
    // Deadline means publication itself is already too late; it still pauses.
    if (!fallback_candidate.pcm.empty() && soft_exit &&
        budget_.status(cancellation_) == ReadError::None) {
        const auto first = (payload.begin.value - fallback_request.begin.value) * bytes_per_sector;
        const auto size = static_cast<std::int64_t>(fallback_candidate.pcm.size());
        auto publish = static_cast<std::int64_t>(bytes.value);
        const auto fits = [&](std::int64_t mapped, std::int64_t length) {
            return mapped >= 0 && mapped + length <= size;
        };
        std::int32_t displacement = history_displacement_;
        auto mapped = first + displacement * 4LL;
        if (!fits(mapped, publish)) {
            displacement = 0;
            mapped = first;
        }
        if (mapped >= 0 && !fits(mapped, publish) && payload.end.value == audio_.end.value &&
            size - mapped > 0 && publish - (size - mapped) <= PlaybackPolicy::maximum_tail_shortfall_frames * 4)
            publish = size - mapped;
        if (fits(mapped, publish)) {
            const auto charge = fallback_candidate.memory_charge;
            if (budget_.reserve(charge)) {
                ReadResponse saved;
                bool copied = true;
                try {
                    saved.pcm = fallback_candidate.pcm;
                } catch (...) {
                    std::vector<std::uint8_t>().swap(saved.pcm);
                    budget_.release(charge);
                    copied = false;
                }
                if (copied) {
                    saved.memory_charge = charge;
                    saved.observation = fallback_candidate.observation;
                    destroy_pcm(result.response, budget_);
                    result.response = std::move(fallback_candidate);
                    fallback_candidate = {};
                    auto &pcm = result.response.pcm;
                    std::move(pcm.begin() + mapped,
                              pcm.begin() + mapped + static_cast<std::ptrdiff_t>(publish), pcm.begin());
                    pcm.resize(static_cast<std::size_t>(publish));
                    result.response.error = ReadError::None;
                    result.tail_shortfall_frames = static_cast<std::uint32_t>(
                        (static_cast<std::int64_t>(bytes.value) - publish) / 4);
                    destroy_pcm(history_, budget_);
                    history_ = std::move(saved);
                    history_displacement_ = displacement;
                    next_ = payload.end;
                    fallback_active_ = true;
                    position_unverified_ = true;
                    result.position_unverified = true;
                    result.alignment_fallback = true;
                    result.paused = false;
                    return result;
                }
            }
        }
    }
    result.paused = paused_ = true;
    return result;
}
} // namespace open2352
