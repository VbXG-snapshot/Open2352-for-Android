// SPDX-License-Identifier: Apache-2.0
#include "open2352/playback.hpp"
#include "simulated_backend.hpp"
#include <cstdlib>
#include <iostream>
#include <stdexcept>
#ifdef _MSC_VER
#include <crtdbg.h>
#endif
#include "open2352/extraction.hpp"
#include <new>
namespace allocation_injection {
thread_local std::size_t fail_at = 0, calls = 0;
thread_local bool active = false;
struct Scope {
    explicit Scope(std::size_t ordinal) noexcept {
        calls = 0;
        fail_at = ordinal;
        active = true;
    }
    ~Scope() noexcept {
        active = false;
        fail_at = 0;
    }
};
} // namespace allocation_injection
// Replacement allocation is executable-local; the installed library is unchanged.
void *operator new(std::size_t bytes) {
    if (allocation_injection::active && bytes >= open2352::bytes_per_sector &&
        ++allocation_injection::calls == allocation_injection::fail_at)
        throw std::bad_alloc();
    if (auto memory = std::malloc(bytes == 0 ? 1 : bytes))
        return memory;
    throw std::bad_alloc();
}
void operator delete(void *memory) noexcept {
    std::free(memory);
}
void operator delete(void *memory, std::size_t) noexcept {
    std::free(memory);
}
void *operator new[](std::size_t bytes) {
    return ::operator new(bytes);
}
void operator delete[](void *memory) noexcept {
    std::free(memory);
}
void operator delete[](void *memory, std::size_t) noexcept {
    std::free(memory);
}
using namespace open2352;
using namespace test_support;
namespace {
struct CopyAudit {
    ReadResponse *saved{nullptr};
    ByteCount charge{};
    int exception{0};
    bool released_live{false};
    bool observed_release{false};
} copy_audit;
Cancellation *copy_cancel = nullptr;
void copy_checkpoint(ReadResponse &saved, SharedBudget &) {
    if (copy_cancel)
        copy_cancel->cancel();
    if (!copy_audit.exception)
        return;
    copy_audit.saved = &saved;
    copy_audit.charge = {saved.pcm.capacity()};
    if (copy_audit.exception == 1)
        throw std::bad_alloc();
    throw std::runtime_error("copy postallocation exception");
}
void release_checkpoint(ByteCount bytes) noexcept {
    if (copy_audit.saved && bytes.value == copy_audit.charge.value) {
        copy_audit.observed_release = true;
        copy_audit.released_live =
            copy_audit.released_live || copy_audit.saved->pcm.capacity() != 0;
        copy_audit.saved = nullptr;
    }
}
} // namespace
// Instrumented source is linked only into this test executable, not the library.
#define OPEN2352_COPY_CHECKPOINT(saved, budget) copy_checkpoint(saved, budget)
#define OPEN2352_RELEASE_CHECKPOINT(bytes) release_checkpoint(bytes)
#include "../src/playback.cpp"
#include "../src/policy.cpp"
int main() {
#ifdef _MSC_VER
    _CrtSetReportMode(_CRT_ASSERT, _CRTDBG_MODE_FILE);
    _CrtSetReportFile(_CRT_ASSERT, _CRTDBG_FILE_STDERR);
#endif
    try {
        for (int displacement_sectors : {1, 4}) {
            VirtualClock time;
            Cancellation stop;
            SharedBudget ledger({}, time);
            const DeviceIdentity device{1, 2, 3, 4};
            ReadSession reads(device, {{0}, {200}}, ledger, stop);
            struct DisplacedBackend final : ReadBackend {
                int steps;
                unsigned calls{0};
                explicit DisplacedBackend(int value) : steps(value) {}
                SectorCount maximum_sectors() const noexcept override { return {32}; }
                ReadResponse read_once(const ReadRequest &request, const Cancellation &) override {
                    const auto shift = std::min<int>(static_cast<int>(calls++), steps);
                    const auto last_begin = 16LL * steps;
                    const auto silence_begin = last_begin + 16 - steps;
                    const auto onset = (last_begin + 24 - steps) * 588 + 312;
                    const AudioRange physical{{request.range.begin.value - shift}, {request.range.end.value - shift}};
                    auto pcm = generate_pcm(physical, 17);
                    for (std::size_t i = 0; i < pcm.size() / 4; ++i) {
                        const auto frame = physical.begin.value * 588 + static_cast<std::int64_t>(i);
                        if (frame >= silence_begin * 588 && frame < onset)
                            std::fill_n(pcm.begin() + static_cast<std::ptrdiff_t>(i * 4), 4, std::uint8_t{0});
                    }
                    ReadResponse response;
                    response.observation = {request.range, request.identity, request.sequence,
                        request.pass, request.cache_epoch, 0};
                    response.pcm = std::move(pcm);
                    return response;
                }
            } drive(displacement_sectors);
            PlaybackSession player({{0}, {200}}, reads, ledger, time, stop);
            for (int n = 0; n <= displacement_sectors; ++n) {
                auto established = player.read(drive, {{4 + 16LL * n}, {20 + 16LL * n}}, {75}, {5100});
                if (established.paused || established.position_unverified)
                    throw std::runtime_error("prior nonzero displacement fixture failed");
                destroy_pcm(established.response, ledger);
            }
            const auto start = 20 + 16LL * displacement_sectors;
            auto result = player.read(drive, {{start}, {start + 16}}, {75}, {5100});
            if (displacement_sectors == 4) {
                // Approved policy change: an unprovable seam no longer pauses playback;
                // it is published only as an explicit unverified alignment fallback.
                // The widened (+-1176, 8/8 guard) reread may now anchor it uniquely.
                const auto &last = result.diagnostic.attempt[result.diagnostic.attempts - 1];
                const bool widened_anchor = !result.alignment_fallback && last.layout == 1 &&
                                            last.acceptable && result.additional_reads == 1;
                const bool unverified = result.alignment_fallback && result.position_unverified;
                if (result.paused || result.response.pcm.size() != 16 * bytes_per_sector ||
                    !(widened_anchor || unverified))
                    throw std::runtime_error("unprovable displaced seam neither widened nor played unverified");
            } else if (result.paused || !result.position_unverified || result.additional_reads != 1) {
                throw std::runtime_error("safe nonzero prior displacement was not nominally reacquired");
            }
            destroy_pcm(result.response, ledger);
            player.reset();
            if (ledger.memory_used().value) throw std::runtime_error("displaced seam leaked charges");
        }
        for (int fault = 0; fault <= 8; ++fault) {
            VirtualClock time;
            Cancellation stop;
            ExtractionPolicy policy;
            if (fault == 8) policy.maximum_memory = {32768 + 2 * 24 * bytes_per_sector};
            SharedBudget ledger(policy, time);
            const DeviceIdentity device{1, 2, 3, 4};
            ReadSession reads(device, {{148200}, {148300}}, ledger, stop);
            struct SilenceOnsetBackend final : ReadBackend {
                unsigned calls{0};
                int fault;
                VirtualClock &time;
                Cancellation &stop;
                SilenceOnsetBackend(int f, VirtualClock &t, Cancellation &s) : fault(f), time(t), stop(s) {}
                static std::vector<std::uint8_t> truth(AudioRange range) {
                    auto pcm = generate_pcm(range, 17);
                    const auto quiet = std::clamp<std::int64_t>(148243 * 588LL + 312 - range.begin.value * 588,
                        0, static_cast<std::int64_t>(pcm.size() / 4));
                    std::fill_n(pcm.begin(), quiet * 4, std::uint8_t{0});
                    return pcm;
                }
                SectorCount maximum_sectors() const noexcept override { return {32}; }
                ReadResponse read_once(const ReadRequest &request, const Cancellation &) override {
                    ++calls;
                    if (request.deadline.milliseconds != 5000)
                        throw std::runtime_error("reacquisition renewed transport budget");
                    if ((calls == 2 || calls == 3) &&
                        (request.range.begin.value != 148235 || request.range.end.value != 148259))
                        throw std::runtime_error("reacquisition changed guarded range");
                    ReadResponse response;
                    response.observation = {request.range, request.identity, request.sequence,
                        request.pass, request.cache_epoch, 0};
                    response.pcm = fault == 4 ? generate_pcm(request.range, 17, Wave::Periodic) : truth(request.range);
                    if (fault == 3 && calls >= 2) response.pcm[4 * bytes_per_sector] = 1;
                    if (calls == 3) {
                        if (fault == 1) response.pcm[12 * bytes_per_sector] ^= 1;
                        if (fault == 2) response.pcm[23 * bytes_per_sector] ^= 1;
                        if (fault == 5) stop.cancel();
                        if (fault == 6) time.time = 5000;
                        if (fault == 7) response.error = ReadError::Medium;
                    }
                    return response;
                }
            } drive(fault, time, stop);
            PlaybackSession player({{148200}, {148300}}, reads, ledger, time, stop);
            auto first = player.read(drive, {{148223}, {148239}}, {75}, {5100});
            if (first.paused || first.position_unverified) throw std::runtime_error("first origin marked recovered");
            destroy_pcm(first.response, ledger);
            const auto history_charge = ledger.memory_used().value;
            auto recovered = player.read(drive, {{148239}, {148255}}, {75}, {5100});
            if (fault == 3 || fault == 4) {
                // Unprovable (non-zero "silence" / periodic) seam: approved policy plays it
                // unverified instead of pausing. Contradicting rereads still pause (1, 2).
                if (recovered.paused || !recovered.alignment_fallback || !recovered.position_unverified ||
                    recovered.response.pcm.size() != 16 * bytes_per_sector)
                    throw std::runtime_error("unprovable silent seam not played as unverified fallback fault=" +
                                             std::to_string(fault));
                destroy_pcm(recovered.response, ledger);
                player.reset();
                if (ledger.memory_used().value) throw std::runtime_error("fallback retained charges");
                continue;
            }
            if (fault != 0) {
                if (!recovered.paused || recovered.response.pcm.capacity() ||
                    ledger.memory_used().value != history_charge || drive.calls > 4)
                    throw std::runtime_error("unsafe silent reacquisition published/leaked fault=" +
                        std::to_string(fault) + " paused=" + std::to_string(recovered.paused) +
                        " fb=" + std::to_string(recovered.alignment_fallback) + " calls=" +
                        std::to_string(drive.calls) + " err=" +
                        std::to_string(static_cast<int>(recovered.response.error)));
                if ((fault == 1 || fault == 2) && drive.calls != 3)
                    throw std::runtime_error("reread disagreement bypassed");
                player.reset();
                if (ledger.memory_used().value) throw std::runtime_error("failed reacquisition retained charges");
                continue;
            }
            if (!recovered.position_unverified) throw std::runtime_error("nominal origin provenance absent");
            if (recovered.paused || recovered.response.error != ReadError::None ||
                recovered.response.pcm != SilenceOnsetBackend::truth({{148239}, {148255}}) ||
                recovered.additional_reads != 1 || drive.calls != 3)
                throw std::runtime_error("901 silence onset must reacquire exact nominal payload with one reread");
            destroy_pcm(recovered.response, ledger);
            auto following = player.read(drive, {{148255}, {148271}}, {75}, {5100});
            if (!following.position_unverified || following.paused || following.response.pcm != SilenceOnsetBackend::truth({{148255}, {148271}}) || drive.calls != 4)
                throw std::runtime_error("reacquisition skipped/repeated subsequent sector");
            destroy_pcm(following.response, ledger);
            auto seeked = player.read(drive, {{148275}, {148291}}, {75}, {5100});
            if (seeked.paused || seeked.position_unverified)
                throw std::runtime_error("seek retained nominal provenance");
            destroy_pcm(seeked.response, ledger);
            player.reset();
            auto reset_read = player.read(drive, {{148239}, {148255}}, {75}, {5100});
            if (reset_read.paused || reset_read.position_unverified)
                throw std::runtime_error("reset retained nominal provenance");
            destroy_pcm(reset_read.response, ledger);
            player.reset();
            if (ledger.memory_used().value) throw std::runtime_error("reacquisition leaked charges");
        }
        {
            VirtualClock time;
            Cancellation stop;
            SharedBudget ledger({}, time);
            const DeviceIdentity device{1, 2, 3, 4};
            ReadSession reads(device, {{0}, {200}}, ledger, stop);
            struct CompletingBackend final : ReadBackend {
                VirtualClock &time;
                unsigned calls{0};
                std::int64_t deadline{0};
                explicit CompletingBackend(VirtualClock &value) : time(value) {}
                SectorCount maximum_sectors() const noexcept override {
                    return {32};
                }
                ReadResponse read_once(const ReadRequest &request, const Cancellation &) override {
                    ++calls;
                    deadline = request.deadline.milliseconds;
                    ReadResponse response;
                    response.observation = {request.range, request.identity,    request.sequence,
                                            request.pass,  request.cache_epoch, 0};
                    response.pcm = generate_pcm(request.range, 17);
                    if (calls == 2) {
                        // First USB chunk arrives at 1001ms; matching CSW at 1100ms.
                        if (deadline < 1100)
                            throw std::runtime_error("transaction abandoned at audio deadline");
                        time.time = 1100;
                    }
                    return response;
                }
            } drive(time);
            PlaybackSession player({{0}, {200}}, reads, ledger, time, stop);
            auto first = player.read(drive, {{20}, {36}}, {75}, {1000});
            destroy_pcm(first.response, ledger);
            const auto history_charge = ledger.memory_used().value;
            auto late = player.read(drive, {{36}, {52}}, {75}, {1000});
            if (drive.deadline != 5000 || late.response.backend_error != ReadError::None ||
                late.response.error != ReadError::Deadline || !late.paused ||
                late.response.pcm.capacity() || late.additional_reads ||
                ledger.memory_used().value != history_charge)
                throw std::runtime_error(
                    "late completed transaction must pause without publication");
            auto blocked = player.read(drive, {{36}, {52}}, {75}, {2000});
            if (!blocked.paused || drive.calls != 2)
                throw std::runtime_error("paused late read dispatched another command");
            player.reset();
            auto resumed = player.read(drive, {{36}, {52}}, {0}, {1100});
            if (resumed.paused || resumed.response.pcm != generate_pcm({{36}, {52}}, 17))
                throw std::runtime_error("explicit reset could not reread failed payload");
            destroy_pcm(resumed.response, ledger);
            player.reset();
            if (ledger.memory_used().value)
                throw std::runtime_error("late completion leaked PCM");
        }
        for (const auto terminal :
             {ReadError::None, ReadError::Cancelled, ReadError::UnitAttention}) {
            VirtualClock time;
            Cancellation stop;
            ExtractionPolicy policy;
            policy.total_time_ms = 1500;
            policy.local_recovery_time_ms = 1500;
            SharedBudget ledger(policy, time);
            const DeviceIdentity device{1, 2, 3, 4};
            ReadSession reads(device, {{0}, {200}}, ledger, stop);
            struct TerminalBackend final : ReadBackend {
                VirtualClock &time;
                Cancellation &stop;
                ReadError terminal;
                unsigned calls{0};
                TerminalBackend(VirtualClock &clock, Cancellation &cancel, ReadError error)
                    : time(clock), stop(cancel), terminal(error) {}
                SectorCount maximum_sectors() const noexcept override {
                    return {32};
                }
                ReadResponse read_once(const ReadRequest &request, const Cancellation &) override {
                    ++calls;
                    if (request.deadline.milliseconds != 1500)
                        throw std::runtime_error("playback exceeded global transport deadline");
                    ReadResponse response;
                    response.observation = {request.range, request.identity,    request.sequence,
                                            request.pass,  request.cache_epoch, 0};
                    response.pcm = generate_pcm(request.range, 17);
                    response.error =
                        terminal == ReadError::UnitAttention ? terminal : ReadError::None;
                    time.time = terminal == ReadError::None ? 1500 : 1100;
                    if (terminal == ReadError::Cancelled)
                        stop.cancel();
                    return response;
                }
            } drive(time, stop, terminal);
            PlaybackSession player({{0}, {200}}, reads, ledger, time, stop);
            auto result = player.read(drive, {{20}, {36}}, {75}, {1000});
            const auto expected = terminal == ReadError::None ? ReadError::Deadline : terminal;
            if (!result.paused || result.response.error != expected ||
                result.response.pcm.capacity() || result.additional_reads ||
                ledger.memory_used().value || drive.calls != 1)
                throw std::runtime_error("late playback lost global/cancel/media termination");
            if (terminal == ReadError::UnitAttention) {
                player.reset();
                auto stale = player.read(drive, {{20}, {36}}, {0}, {1100});
                if (stale.response.error != ReadError::StaleIdentity || drive.calls != 1)
                    throw std::runtime_error("late media invalidation was not sticky");
            }
        }
        {
            VirtualClock time;
            time.time = 500;
            Cancellation stop;
            SharedBudget ledger({}, time);
            const DeviceIdentity device{1, 2, 3, 4};
            ReadSession reads(device, {{0}, {200}}, ledger, stop);
            struct DeadlineBackend final : ReadBackend {
                VirtualClock &time;
                std::vector<std::int64_t> deadlines;
                explicit DeadlineBackend(VirtualClock &value) : time(value) {}
                SectorCount maximum_sectors() const noexcept override {
                    return {32};
                }
                ReadResponse read_once(const ReadRequest &request, const Cancellation &) override {
                    deadlines.push_back(request.deadline.milliseconds);
                    ReadResponse response;
                    response.observation = {request.range, request.identity,    request.sequence,
                                            request.pass,  request.cache_epoch, 0};
                    response.error = ReadError::Medium;
                    time.time += 100;
                    return response;
                }
            } drive(time);
            PlaybackSession player({{0}, {200}}, reads, ledger, time, stop);
            auto failed = player.read(drive, {{20}, {36}}, {75}, {10000});
            if (!failed.paused || drive.deadlines != std::vector<std::int64_t>{5500, 5500, 5500})
                throw std::runtime_error(
                    "buffered command ignored exhaustion budget or recovery reset it");
            player.reset();
            time.time = 2000;
            drive.deadlines.clear();
            failed = player.read(drive, {{20}, {36}}, {0}, {2000});
            if (!failed.paused || drive.deadlines != std::vector<std::int64_t>{7000})
                throw std::runtime_error("empty seek startup lacks bounded acquisition budget");
            player.reset();
            time.time = 2000;
            drive.deadlines.clear();
            failed = player.read(drive, {{20}, {36}}, {75}, {2500});
            if (!failed.paused || drive.deadlines != std::vector<std::int64_t>{7000, 7000, 7000})
                throw std::runtime_error("recovery renewed or shortened transport completion cap");
        }
        {
            VirtualClock time;
            Cancellation stop;
            SharedBudget ledger({}, time);
            const DeviceIdentity device{1, 2, 3, 4};
            ReadSession reads(device, {{0}, {200}}, ledger, stop);
            SimulatedBackend drive(time);
            PlaybackSession player({{0}, {200}}, reads, ledger, time, stop);
            auto first = player.read(drive, {{20}, {36}}, {75}, {1000});
            destroy_pcm(first.response, ledger);
            const auto history_charge = ledger.memory_used().value;
            copy_cancel = &stop;
            auto rejected = player.read(drive, {{36}, {52}}, {75}, {1000});
            copy_cancel = nullptr;
            if (!rejected.paused || rejected.response.error != ReadError::Cancelled ||
                rejected.response.pcm.capacity() || ledger.memory_used().value != history_charge)
                throw std::runtime_error("cancel during copy published or mutated history");
            const auto calls = drive.calls;
            auto blocked = player.read(drive, {{52}, {68}}, {75}, {1000});
            if (!blocked.paused || blocked.response.pcm.capacity() || drive.calls != calls)
                throw std::runtime_error("output followed failed publication");
            player.reset();
            if (ledger.memory_used().value)
                throw std::runtime_error("cancel copy leaked history");
        }
        for (bool silence : {false, true}) {
            struct ComparisonClock final : MonotonicClock {
                mutable std::int64_t time{0};
                mutable unsigned comparison_ticks{0};
                bool comparing{false};
                std::int64_t now_ms() const noexcept override {
                    if (comparing) {
                        ++comparison_ticks;
                        return ++time;
                    }
                    return time;
                }
            } time;
            Cancellation stop;
            ExtractionPolicy policy;
            policy.cancellation_check_frames = 1;
            SharedBudget ledger(policy, time);
            const DeviceIdentity device{1, 2, 3, 4};
            ReadSession reads(device, {{0}, {200}}, ledger, stop);
            struct TimedBackend final : ReadBackend {
                ComparisonClock &time;
                bool silence;
                unsigned calls{0};
                TimedBackend(ComparisonClock &value, bool quiet) : time(value), silence(quiet) {}
                SectorCount maximum_sectors() const noexcept override {
                    return {24};
                }
                ReadResponse read_once(const ReadRequest &request, const Cancellation &) override {
                    ++calls;
                    ReadResponse response;
                    response.observation = {request.range, request.identity,    request.sequence,
                                            request.pass,  request.cache_epoch, 0};
                    response.pcm = generate_pcm(request.range, 17,
                                                silence ? Wave::Silence : Wave::Deterministic);
                    if (calls == 2)
                        response.pcm[4 * bytes_per_sector] ^= 1;
                    if (calls == 3) {
                        // Publication/recovery deadline remains exhaustion 1000 - 100,
                        // independently of the transport completion cap.
                        time.time = 892;
                        time.comparing = true;
                    }
                    return response;
                }
            } drive(time, silence);
            PlaybackSession player({{0}, {200}}, reads, ledger, time, stop);
            auto first = player.read(drive, {{20}, {36}}, {75}, {1000});
            destroy_pcm(first.response, ledger);
            const auto history_charge = ledger.memory_used().value;
            auto expired = player.read(drive, {{36}, {52}}, {75}, {1000});
            if (!expired.paused || expired.response.error != ReadError::Deadline ||
                expired.response.pcm.capacity() || ledger.memory_used().value != history_charge ||
                drive.calls != 3 || time.comparison_ticks < 8)
                throw std::runtime_error("recovery deadline ignored DURING comparison");
            auto blocked = player.read(drive, {{52}, {68}}, {75}, {1000});
            if (!blocked.paused || blocked.response.pcm.capacity() || drive.calls != 3)
                throw std::runtime_error("comparison timeout skipped failed range");
            player.reset();
            if (ledger.memory_used().value)
                throw std::runtime_error("comparison timeout leaked history");
        }
        // Regression: a drifted session must keep playing through the final block of
        // the audio range, where no right guard sectors can be requested. Frames
        // displaced beyond the range end are unreadable; only the verified prefix
        // is published, and the shortfall is bounded by the policy cap.
        struct StepDriftBackend final : ReadBackend {
            std::int64_t step, limit;
            std::uint32_t calls{0};
            StepDriftBackend(std::int64_t s, std::int64_t l) : step(s), limit(l) {}
            SectorCount maximum_sectors() const noexcept override { return {32}; }
            ReadResponse read_once(const ReadRequest &request, const Cancellation &) override {
                const auto raw = static_cast<std::int64_t>(calls++) * step;
                const auto shift = step < 0 ? std::max(raw, limit) : std::min(raw, limit);
                ReadResponse response;
                response.observation = {request.range, request.identity, request.sequence,
                                        request.pass, request.cache_epoch, 0};
                response.pcm = generate_pcm(request.range, 17, Wave::Deterministic, shift);
                return response;
            }
        };
        struct DriftCase {
            std::int64_t step, limit, shortfall_frames;
            bool tail_pauses;
        };
        for (const auto drift : {DriftCase{1, 1, 0, false}, DriftCase{-1, -1, 1, false},
                                 DriftCase{30, 30, 0, false}, DriftCase{-30, -30, 30, false},
                                 DriftCase{-300, -588, 588, false},
                                 DriftCase{-300, -900, 0, true}}) {
            VirtualClock time;
            Cancellation stop;
            SharedBudget ledger({}, time);
            const DeviceIdentity device{1, 2, 3, 4};
            ReadSession reads(device, {{0}, {200}}, ledger, stop);
            StepDriftBackend drive(drift.step, drift.limit);
            PlaybackSession player({{0}, {200}}, reads, ledger, time, stop);
            const auto label = " step=" + std::to_string(drift.step) +
                               " limit=" + std::to_string(drift.limit);
            for (std::int64_t begin = 20; begin < 200; begin += 16) {
                const AudioRange payload{{begin}, {std::min<std::int64_t>(begin + 16, 200)}};
                auto block = player.read(drive, payload, {75}, {1000});
                const bool tail = payload.end.value == 200;
                if (tail && drift.tail_pauses) {
                    if (!block.paused || block.response.pcm.capacity())
                        throw std::runtime_error("tail shortfall above cap published" + label);
                    break;
                }
                auto truth = generate_pcm(payload, 17);
                if (tail)
                    truth.resize(truth.size() - static_cast<std::size_t>(drift.shortfall_frames) * 4);
                if (block.paused || block.response.error != ReadError::None ||
                    block.response.pcm != truth)
                    throw std::runtime_error("drifted playback failed at audio range end:" + label +
                                             " lba=" + std::to_string(begin) + " error=" +
                                             std::to_string(static_cast<int>(block.response.error)) +
                                             " extra=" + std::to_string(block.additional_reads) +
                                             " bytes=" + std::to_string(block.response.pcm.size()));
                destroy_pcm(block.response, ledger);
            }
            player.reset();
            if (ledger.memory_used().value)
                throw std::runtime_error("range end drift leaked charges" + label);
        }
        // A short publication is only legal at the audio range end: with the same
        // drift, a block ending earlier must still be complete.
        {
            VirtualClock time;
            Cancellation stop;
            SharedBudget ledger({}, time);
            const DeviceIdentity device{1, 2, 3, 4};
            ReadSession reads(device, {{0}, {200}}, ledger, stop);
            StepDriftBackend drive(-30, -30);
            PlaybackSession player({{0}, {200}}, reads, ledger, time, stop);
            for (std::int64_t begin = 148; begin <= 180; begin += 16) {
                const AudioRange payload{{begin}, {begin + 16}};
                auto block = player.read(drive, payload, {75}, {1000});
                if (block.paused || block.response.pcm != generate_pcm(payload, 17))
                    throw std::runtime_error("non-final playback block was shortened");
                destroy_pcm(block.response, ledger);
            }
            player.reset();
        }
        // A block ending inside the final guard (payload.end < audio end, partial right
        // guard) must not be shortened even when drift exceeds that partial guard.
        {
            VirtualClock time;
            Cancellation stop;
            SharedBudget ledger({}, time);
            const DeviceIdentity device{1, 2, 3, 4};
            ReadSession reads(device, {{0}, {200}}, ledger, stop);
            StepDriftBackend drive(-300, -900);
            PlaybackSession player({{0}, {200}}, reads, ledger, time, stop);
            bool paused = false;
            for (std::int64_t begin = 23; begin < 199 && !paused; begin += 16) {
                const AudioRange payload{{begin}, {begin + 16}};
                auto block = player.read(drive, payload, {75}, {1000});
                paused = block.paused;
                if (!paused && block.response.pcm.size() != pcm_bytes(payload)->value)
                    throw std::runtime_error("block before audio range end was shortened");
                destroy_pcm(block.response, ledger);
            }
            if (!paused)
                throw std::runtime_error("partial right guard drift fixture did not pause");
            player.reset();
        }
        // Field regression (debug-442888/f6b521): low-information track tails never
        // yield a unique seam mapping. Playback must widen the layout, reread across
        // the previous block, and finally keep playing marked unverified, not pause.
        {
            VirtualClock time;
            Cancellation stop;
            SharedBudget ledger({}, time);
            const DeviceIdentity device{1, 2, 3, 4};
            ReadSession reads(device, {{0}, {200}}, ledger, stop);
            struct QuietTailBackend final : ReadBackend {
                std::vector<AudioRange> ranges;
                SectorCount maximum_sectors() const noexcept override { return {32}; }
                ReadResponse read_once(const ReadRequest &request, const Cancellation &) override {
                    ranges.push_back(request.range);
                    ReadResponse response;
                    response.observation = {request.range, request.identity, request.sequence,
                                            request.pass, request.cache_epoch, 0};
                    response.pcm = generate_pcm(request.range, 17, Wave::Periodic);
                    return response;
                }
            } drive;
            PlaybackSession player({{0}, {200}}, reads, ledger, time, stop);
            auto first = player.read(drive, {{20}, {36}}, {75}, {5100});
            if (first.paused) throw std::runtime_error("quiet tail fixture first block paused");
            destroy_pcm(first.response, ledger);
            auto tail = player.read(drive, {{36}, {52}}, {75}, {5100});
            if (tail.paused || tail.response.error != ReadError::None ||
                tail.response.pcm.size() != 16 * bytes_per_sector)
                throw std::runtime_error("quiet tail paused instead of unverified playback");
            if (!tail.position_unverified || !tail.alignment_fallback || tail.additional_reads != 2)
                throw std::runtime_error("quiet tail fallback not marked unverified");
            const std::vector<std::pair<std::int64_t, std::int64_t>> expected{
                {16, 40}, {32, 56}, {28, 60}, {24, 56}};
            if (drive.ranges.size() != expected.size())
                throw std::runtime_error("quiet tail read count wrong");
            for (std::size_t i = 0; i < expected.size(); ++i)
                if (drive.ranges[i].begin.value != expected[i].first ||
                    drive.ranges[i].end.value != expected[i].second)
                    throw std::runtime_error("quiet tail retry layout not widened/previous-block reread at " +
                                             std::to_string(i));
            destroy_pcm(tail.response, ledger);
            auto following = player.read(drive, {{52}, {68}}, {75}, {5100});
            if (following.paused || following.response.pcm.size() != 16 * bytes_per_sector)
                throw std::runtime_error("playback stopped after unverified quiet tail");
            destroy_pcm(following.response, ledger);
            player.reset();
            if (ledger.memory_used().value) throw std::runtime_error("quiet tail fallback leaked charges");
        }
        VirtualClock clock;
        Cancellation cancellation;
        ExtractionPolicy resources;
        SharedBudget budget(resources, clock);
        const DeviceIdentity identity{1, 2, 3, 4};
        ReadSession reader(identity, {{0}, {200}}, budget, cancellation);
        SimulatedBackend backend(clock);
        PlaybackSession playback({{0}, {200}}, reader, budget, clock, cancellation);
        if (PlaybackPolicy{}.ready({149}) || !PlaybackPolicy{}.ready({150}) ||
            !PlaybackPolicy{}.ready({300}) || !PlaybackPolicy{}.accepts_queue({300}) ||
            PlaybackPolicy{}.accepts_queue({301}))
            throw std::runtime_error("playback watermarks wrong");
        auto first = playback.read(backend, {{20}, {36}}, {75}, {1000});
        if (first.quality != Quality::ReadOnly || first.paused ||
            first.response.error != ReadError::None)
            throw std::runtime_error("normal playback not read-only");
        destroy_pcm(first.response, budget);
        if (budget.memory_used().value == 0)
            throw std::runtime_error("live playback history uncharged");
        backend.alternating_offset = true;
        backend.offset = 1;
        auto shifted = playback.read(backend, {{36}, {52}}, {75}, {1000});
        if (shifted.paused || shifted.response.pcm != generate_pcm({{36}, {52}}, 17))
            throw std::runtime_error("playback relative drift not aligned");
        destroy_pcm(shifted.response, budget);
        playback.reset();
        backend.alternating_offset = false;
        backend.fault = Fault::Short;
        const auto before = backend.calls;
        auto failure = playback.read(backend, {{36}, {52}}, {75}, {1000});
        if (!failure.paused || failure.additional_reads != 2 || backend.calls - before != 3)
            throw std::runtime_error("playback recovery not bounded");
        const auto stopped = backend.calls;
        auto blocked = playback.read(backend, {{52}, {68}}, {75}, {1000});
        if (!blocked.paused || backend.calls != stopped)
            throw std::runtime_error("paused playback skipped failed range");
        playback.reset();
        auto expired = playback.read(backend, {{52}, {68}}, {1}, {90});
        if (!expired.paused || expired.additional_reads != 0)
            throw std::runtime_error("late playback recovery dispatched");
        playback.reset();
        backend.fault = Fault::None;
        clock.time = 0;
        auto seeked = playback.read(backend, {{100}, {116}}, {75}, {1000});
        if (seeked.paused || seeked.response.pcm != generate_pcm({{100}, {116}}, 17))
            throw std::runtime_error("seek retained old mapping");
        destroy_pcm(seeked.response, budget);
        playback.reset();
        backend.fault = Fault::Deadline;
        auto bounded = playback.read(backend, {{120}, {136}}, {75}, {800});
        if (!bounded.paused || bounded.additional_reads != 0)
            throw std::runtime_error("exhausted deadline started recovery");
        if (budget.memory_used().value != 0)
            throw std::runtime_error("playback retained charge");
        ExtractionPolicy limited;
        limited.maximum_memory = {2 * 24 * bytes_per_sector};
        SharedBudget limited_budget(limited, clock);
        ReadSession limited_reader(identity, {{0}, {200}}, limited_budget, cancellation);
        SimulatedBackend limited_backend(clock);
        clock.time = 0;
        PlaybackSession limited_playback({{0}, {200}}, limited_reader, limited_budget, clock,
                                         cancellation);
        auto capped = limited_playback.read(limited_backend, {{20}, {36}}, {75}, {1000});
        if (!capped.paused || capped.response.error != ReadError::MemoryLimit ||
            limited_budget.memory_used().value != 0)
            throw std::runtime_error("playback nested scratch escaped cap");
        for (const auto exception : {1, 2}) {
            VirtualClock time;
            Cancellation stop;
            SharedBudget ledger({}, time);
            ReadSession reads(identity, {{0}, {200}}, ledger, stop);
            SimulatedBackend drive(time);
            PlaybackSession player({{0}, {200}}, reads, ledger, time, stop);
            copy_audit = {};
            copy_audit.exception = exception;
            auto failed_copy = player.read(drive, {{20}, {36}}, {75}, {1000});
            if (!copy_audit.observed_release || copy_audit.released_live)
                throw std::runtime_error(
                    "history copy storage not destroyed before reservation release");
            if (!failed_copy.paused || failed_copy.response.error != ReadError::MemoryLimit ||
                failed_copy.response.pcm.capacity() != 0 || ledger.memory_used().value != 0)
                throw std::runtime_error("history copy exception published/leaked");
            copy_audit = {};
        }
        struct AllocBackend final : ReadBackend {
            std::uint32_t calls{0};
            SectorCount maximum_sectors() const noexcept override {
                return {32};
            }
            ReadResponse read_once(const ReadRequest &request, const Cancellation &) override {
                ++calls;
                ReadResponse value;
                value.observation = {request.range, request.identity,    request.sequence,
                                     request.pass,  request.cache_epoch, 0};
                value.pcm.resize(static_cast<std::size_t>(request.maximum_response_bytes.value), 0);
                return value;
            }
        };
        for (const auto ordinal : {1U, 2U}) {
            VirtualClock time;
            Cancellation stop;
            SharedBudget ledger({}, time);
            ReadSession reads(identity, {{0}, {200}}, ledger, stop);
            AllocBackend drive;
            PlaybackSession player({{0}, {200}}, reads, ledger, time, stop);
            PlaybackRead result;
            {
                allocation_injection::Scope fail(ordinal);
                result = player.read(drive, {{20}, {36}}, {75}, {1000});
            }
            if (result.response.error != ReadError::MemoryLimit || !result.paused ||
                result.response.pcm.capacity() || ledger.memory_used().value || drive.calls != 1)
                throw std::runtime_error("owned PCM/history allocation failure escaped or leaked");
        }
        struct EmptySink final : PcmSink {
            std::uint32_t writes{0};
            ReadError append(AudioRange, const std::uint8_t *, ByteCount) override {
                ++writes;
                return ReadError::None;
            }
        };
        for (const auto ordinal : {1U, 2U, 3U, 4U, 5U}) {
            VirtualClock time;
            Cancellation stop;
            AllocBackend drive;
            EmptySink output;
            CacheEvaluation model{identity, CacheState::EvaluatedEviction, 1};
            model.cache_bound = {1};
            ExtractionSession extract(identity, {{0}, {200}}, {}, model, time, stop);
            ExtractionResult result;
            {
                allocation_injection::Scope fail(ordinal);
                result = extract.extract(drive, {{60}, {76}}, output);
            }
            if (result.termination != ReadError::MemoryLimit ||
                result.quality == Quality::LocallyConsistent || output.writes ||
                extract.memory_used().value)
                throw std::runtime_error(
                    "window/eviction/target allocation failure escaped or published");
            if ((ordinal == 1 && drive.calls != 0) || (ordinal > 1 && drive.calls != ordinal - 1))
                throw std::runtime_error("allocation failure caused hidden retry");
        }
        std::cout << "PASS playback allocation_sites=window,eviction,target,history\n";
        return 0;
    } catch (const std::exception &error) {
        std::cerr << "FAIL " << error.what() << '\n';
        return 1;
    }
}
