// SPDX-License-Identifier: Apache-2.0
#include "open2352/alignment.hpp"
#include "simulated_backend.hpp"
#include <atomic>
#include <chrono>
#include <iostream>
#include <stdexcept>
#include <thread>
using namespace open2352;
using namespace test_support;
int main() {
    try {
        Cancellation cancel;
        const AudioRange request{{10}, {34}};
        const AudioRange payload{{14}, {30}};
        auto reference = generate_pcm(request, 17);
        for (auto shift : {-1176, -588, -587, -1, 1, 587, 588, 1176}) {
            auto changed = generate_pcm(request, 17, Wave::Deterministic, shift);
            const auto aligned =
                align_pcm(reference, request, changed, request, payload, 1176, cancel);
            if (aligned.error != ReadError::None || !aligned.acceptable ||
                aligned.shift_frames != -shift) {
                throw std::runtime_error("whole stereo-frame displacement not uniquely aligned");
            }
        }
        if (align_pcm(reference, request, reference, request, payload, 588, cancel, 0).error !=
            ReadError::InvalidPolicy) {
            throw std::runtime_error("invalid comparison interval accepted");
        }
        auto damaged = reference;
        damaged[7 * 2352 + 1] ^= 0x80;
        damaged[15 * 2352 + 3] ^= 0x20;
        const auto located = align_pcm(reference, request, damaged, request, payload, 588, cancel);
        if (!located.differences || located.differences->begin.value != 16 ||
            located.differences->end.value != 27) {
            throw std::runtime_error(
                "full overlap differences not localized with one-sector margins");
        }
        auto silence = generate_pcm(request, 17, Wave::Silence);
        auto ambiguous = align_pcm(silence, request, silence, request, payload, 588, cancel);
        if (!ambiguous.acceptable || !ambiguous.ambiguous) {
            throw std::runtime_error(
                "all complete equivalent silence mappings allowed with ambiguity");
        }
        const AudioRange end_request{{5740}, {5748}};
        const AudioRange end_reference{{5724}, {5748}};
        const AudioRange end_payload{{5744}, {5748}};
        const auto end_silence = align_pcm(generate_pcm(end_reference, 17, Wave::Silence),
            end_reference, generate_pcm(end_request, 17, Wave::Silence), end_request,
            end_payload, 588, cancel);
        if (!end_silence.acceptable || !end_silence.ambiguous || end_silence.shift_frames != 0)
            throw std::runtime_error("track-end silence with clipped guards rejected");
        const auto start_silence = align_pcm(silence, request, silence, request,
            {{10}, {14}}, 588, cancel);
        if (!start_silence.acceptable || !start_silence.ambiguous)
            throw std::runtime_error("track-start silence with clipped guards rejected");
        const auto periodic = generate_pcm(request, 17, Wave::Periodic);
        if (align_pcm(periodic, request, periodic, request, payload, 588, cancel).acceptable)
            throw std::runtime_error("sparse periodic mappings fabricated unique position");
        auto low_information = silence;
        for (std::size_t frame = 4 * 588; frame < 16 * 588; frame += 13)
            low_information[frame * 4] = 1;
        low_information[11 * 2352] = 2;
        const auto low_aligned = align_pcm(low_information, request, low_information,
                                           request, payload, 588, cancel);
        if (!low_aligned.acceptable || low_aligned.shift_frames != 0)
            throw std::runtime_error("unique low-information full content rejected");
        // Runtime seam geometry: the nominal eight-sector overlap is silent,
        // but candidate music begins immediately outside it. This characterizes
        // the rejection without asserting that ambiguous position is safe.
        const AudioRange seam_old_range{{148219}, {148243}};
        const AudioRange seam_new_range{{148235}, {148259}};
        const AudioRange seam_anchor{{148237}, {148241}};
        auto seam_old = generate_pcm(seam_old_range, 17, Wave::Silence);
        auto seam_new = generate_pcm(seam_new_range, 17, Wave::Silence);
        const auto all_silent_seam = align_pcm(seam_old, seam_old_range, seam_new,
            seam_new_range, seam_anchor, 588, cancel);
        if (!all_silent_seam.acceptable || !all_silent_seam.ambiguous ||
            !all_silent_seam.overlap_equal || all_silent_seam.shift_frames != 0)
            throw std::runtime_error("all-silent staggered seam rejected");
        for (const auto onset_frames : {0, 300, 312, 588}) {
            auto boundary_music = seam_new;
            std::fill(boundary_music.begin() + (8 * 588 + onset_frames) * 4,
                      boundary_music.end(), std::uint8_t{1});
            if (!std::equal(seam_old.begin() + 16 * 2352, seam_old.end(),
                            boundary_music.begin()))
                throw std::runtime_error("synthetic nominal overlap is not identical silence");
            // Independently enumerate the hand-derived seven-sector common
            // interval, beginning one sector into the candidate at shift zero.
            int exact_mappings = 0;
            for (int shift = -588; shift <= 588; ++shift) {
                if (std::equal(seam_old.begin() + 17 * 2352, seam_old.end(),
                               boundary_music.begin() + (588 + shift) * 4))
                    ++exact_mappings;
            }
            if (exact_mappings != 589 + onset_frames)
                throw std::runtime_error("unexpected silent seam mapping count");
            const auto seam = align_pcm(seam_old, seam_old_range, boundary_music,
                seam_new_range, seam_anchor, 588, cancel);
            std::cout << "silent_seam onset_frames=" << onset_frames
                      << " mappings=" << exact_mappings << "/1177 acceptable="
                      << seam.acceptable << " ambiguous=" << seam.ambiguous
                      << " shift=" << seam.shift_frames << '\n';
            if (seam.error != ReadError::None || seam.shift_frames != 0 || seam.single_sided ||
                seam.acceptable != (onset_frames == 588) ||
                seam.ambiguous != (onset_frames == 588))
                throw std::runtime_error("partial silent mappings fabricated position");
            // Both -588 and zero match the seam, but the actual 16-sector
            // playback payload [148239,148255) crosses the music onset.
            if (std::equal(boundary_music.begin() + 4 * 2352,
                           boundary_music.begin() + 20 * 2352,
                           boundary_music.begin() + 3 * 2352))
                throw std::runtime_error("fixture failed to distinguish emitted payload mappings");
        }
        auto corrupt_seam = seam_new;
        corrupt_seam[4 * 2352] = 1;
        if (align_pcm(seam_old, seam_old_range, corrupt_seam, seam_new_range,
                      seam_anchor, 588, cancel).acceptable)
            throw std::runtime_error("corrupt silent seam accepted");
        struct WorkClock final : MonotonicClock {
            mutable int calls{0};
            std::int64_t now_ms() const noexcept override { ++calls; return 0; }
        } work;
        const auto bounded_silence = align_pcm(silence, request, silence, request,
            payload, 588, cancel, 4096, &work, MonotonicDeadline{1000});
        if (!bounded_silence.acceptable || work.calls > 100)
            throw std::runtime_error("constant content requires window-times-payload work");
        auto broken = reference;
        for (std::size_t i = broken.size(); i-- > 12 * 2352 + 4;) {
            broken[i] = broken[i - 4];
        }
        if (align_pcm(reference, request, broken, request, payload, 588, cancel).acceptable) {
            throw std::runtime_error("bidirectional inconsistent alignment accepted");
        }
        auto transient_silence = silence;
        std::copy(reference.begin() + 12 * 2352, reference.end(),
                  transient_silence.begin() + 12 * 2352);
        const auto transition =
            align_pcm(transient_silence, request, transient_silence, request, payload, 588, cancel);
        if (!transition.acceptable || transition.shift_frames != 0 || !transition.overlap_equal)
            throw std::runtime_error("complete identical music/silence transition rejected");
        auto fade = reference;
        std::fill(fade.begin() + 12 * 2352, fade.end(), std::uint8_t{0});
        const auto faded = align_pcm(fade, request, fade, request, payload, 588, cancel);
        if (!faded.acceptable || faded.shift_frames != 0 || !faded.overlap_equal)
            throw std::runtime_error("complete identical fade to silence rejected");
        auto damaged_fade = fade;
        damaged_fade[10 * 2352] ^= 0x80;
        if (align_pcm(fade, request, damaged_fade, request, payload, 588, cancel).acceptable)
            throw std::runtime_error("damaged low-information transition accepted");
        auto shifted_fade = fade;
        std::move_backward(shifted_fade.begin(), shifted_fade.end() - 4, shifted_fade.end());
        const auto shifted_transition =
            align_pcm(fade, request, shifted_fade, request, payload, 588, cancel);
        if (!shifted_transition.acceptable || shifted_transition.shift_frames != 1)
            throw std::runtime_error("shifted fade did not establish full-content mapping");
        const auto outside = generate_pcm({{11}, {35}}, 17, Wave::Deterministic, 589);
        if (align_pcm(reference, request, outside, request, payload, 1176, cancel).acceptable)
            throw std::runtime_error("out-of-window offset accepted");
        cancel.cancel();
        if (align_pcm(reference, request, reference, request, payload, 588, cancel).error !=
            ReadError::Cancelled) {
            throw std::runtime_error("comparison cancellation ignored");
        }
        struct ComparisonClock final : MonotonicClock {
            Cancellation &signal;
            mutable std::int64_t time{0};
            explicit ComparisonClock(Cancellation &value) : signal(value) {}
            std::int64_t now_ms() const noexcept override {
                if (++time == 10)
                    signal.cancel();
                return time;
            }
        };
        Cancellation virtual_cancel;
        ComparisonClock comparison_clock(virtual_cancel);
        const auto timed =
            align_pcm(silence, request, silence, request, payload, 588, virtual_cancel, 4096,
                      &comparison_clock, MonotonicDeadline{1000});
        if (timed.error != ReadError::Cancelled || comparison_clock.time - 10 > 50)
            throw std::runtime_error("virtual non-I/O cancellation latency exceeded target");
        std::cout << "virtual_cancel_latency_ms=" << comparison_clock.time - 10 << '\n';
        Cancellation deadline_cancel;
        ComparisonClock deadline_clock(deadline_cancel);
        const auto timed_out =
            align_pcm(silence, request, silence, request, payload, 588, deadline_cancel, 4096,
                      &deadline_clock, MonotonicDeadline{2});
        if (timed_out.error != ReadError::Deadline)
            throw std::runtime_error("comparison deadline ignored");
        Cancellation asynchronous;
        std::atomic<bool> started{false};
        AlignmentResult cancelled;
        auto large = generate_pcm({{0}, {4096}}, 17, Wave::Silence);
        std::thread worker([&] {
            started.store(true, std::memory_order_release);
            cancelled = align_pcm(large, {{0}, {4096}}, large, {{0}, {4096}}, {{8}, {4088}}, 1176,
                                  asynchronous, 1);
        });
        while (!started.load(std::memory_order_acquire))
            std::this_thread::yield();
        const auto signalled = std::chrono::steady_clock::now();
        asynchronous.cancel();
        worker.join();
        const auto latency =
            std::chrono::duration<double, std::milli>(std::chrono::steady_clock::now() - signalled)
                .count();
        std::cout << "observed_cancel_error=" << static_cast<int>(cancelled.error)
                  << " latency_ms=" << latency << '\n';
        if (cancelled.error != ReadError::Cancelled || latency > 50.0)
            throw std::runtime_error("non-I/O cancellation exceeded 50ms target");
        std::cout << "PASS alignment cancel_latency_ms=" << latency << '\n';
        return 0;
    } catch (const std::exception &error) {
        std::cerr << "FAIL " << error.what() << '\n';
        return 1;
    }
}
