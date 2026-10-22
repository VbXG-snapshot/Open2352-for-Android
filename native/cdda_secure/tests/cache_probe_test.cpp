// SPDX-License-Identifier: Apache-2.0
#include "open2352/cache_probe.hpp"
#include "open2352/extraction.hpp"
#include "simulated_backend.hpp"
#include <cstdlib>
#include <iostream>
using namespace open2352;
using namespace test_support;
static void expect(bool condition, const char *message) {
    if (!condition) {
        std::cerr << message << '\n';
        std::exit(1);
    }
}
int main() {
    const DeviceIdentity identity{0, 0, 0, 7};
    {
        VirtualClock clock;
        Cancellation stop;
        SharedBudget budget({}, clock);
        SimulatedBackend backend(clock);
        backend.sector_cap = 32;
        backend.fail_above_sectors = 16;
        const ProbeAudioExtent audio[]{{{{0}, {28038}}, 0}};
        const auto result = probe_cache(backend, identity, audio, 1, budget, clock, stop);
        expect(result.assessment.execution == ProbeExecution::Completed,
               "probe worksets must use conservative extraction payload chunks");
        expect(result.assessment.consumed.sectors.value == 2040 && result.sample_count == 24,
               "chunking must retain complete workset sizes and target samples");
        for (const auto &request : backend.requests)
            expect(request.range.end.value - request.range.begin.value <= 16,
                   "probe command exceeded existing extraction payload size");
        expect(!result.assessment.qualification, "chunking must not qualify cache");
    }
    const ProbeAudioExtent extents[]{{{{0}, {1800}}, 0}, {{{2000}, {3800}}, 2}};
    {
        VirtualClock clock;
        Cancellation stop;
        SharedBudget budget({}, clock);
        SimulatedBackend backend(clock);
        auto result = probe_cache(backend, identity, extents, 2, budget, clock, stop);
        expect(result.assessment.execution == ProbeExecution::Completed, "legal probe completes");
        expect(backend.calls > 0 && backend.calls == result.assessment.consumed.commands,
               "real commands charged");
        expect(result.assessment.consumed.sectors.value == 2040,
               "three A/A and three A/W/A stages each");
        expect(!result.assessment.qualification && !result.assessment.qualified_for(identity),
               "timing and matching never qualify");
        expect(result.assessment.clues.matching_pcm && result.sample_count == 24,
               "bounded raw target observations retained");
        expect(budget.reads() == backend.calls && budget.memory_used().value == 0,
               "shared ledger and cleanup");
        for (const auto &request : backend.requests) {
            expect(contains(extents[0].audio, request.range) ||
                       contains(extents[1].audio, request.range),
                   "no mixed mode crossing");
            expect(request.cache_epoch == 0 && request.deadline.milliseconds <= 15000,
                   "no fake epoch and child deadline");
        }
    }
    {
        VirtualClock clock;
        Cancellation stop;
        SharedBudget budget({}, clock);
        SimulatedBackend backend(clock);
        const ProbeAudioExtent short_disc[]{{{{100}, {102}}, 4}};
        auto result = probe_cache(backend, identity, short_disc, 1, budget, clock, stop);
        expect(result.assessment.execution == ProbeExecution::Completed &&
                   result.assessment.clues.skipped_targets > 0,
               "short disc skips remote work");
        expect(backend.calls == 4, "two legal distinct targets A/A only");
    }
    {
        VirtualClock clock;
        Cancellation stop;
        SharedBudget budget({}, clock);
        SimulatedBackend backend(clock);
        auto result =
            probe_cache(backend, identity, extents, 2, budget, clock, stop, {15000, 4096, 1});
        expect(result.assessment.execution == ProbeExecution::Incomplete && backend.calls == 1,
               "child command cap");
        expect(budget.status(stop) == ReadError::None &&
                   budget.consume_read(stop) == ReadError::None,
               "child exhaustion leaves parent usable");
    }
    {
        VirtualClock clock;
        Cancellation stop;
        ExtractionPolicy policy;
        policy.maximum_reads = 2;
        SharedBudget budget(policy, clock);
        SimulatedBackend backend(clock);
        auto result = probe_cache(backend, identity, extents, 2, budget, clock, stop);
        expect(result.assessment.execution == ProbeExecution::Incomplete && backend.calls == 2,
               "parent remaining hard cap");
    }
    {
        VirtualClock clock;
        Cancellation stop;
        SharedBudget budget({}, clock);
        SimulatedBackend backend(clock);
        backend.fault = Fault::FlipOnce;
        auto result = probe_cache(backend, identity, extents, 2, budget, clock, stop);
        expect(result.discrepancy_count == 1 && result.discrepancies[0].track_index == 0 &&
                   result.discrepancies[0].lba.value == 0,
               "position evidence not discarded");
        expect(result.assessment.clues.discrepant_targets == 1 &&
                   !result.assessment.clues.matching_pcm,
               "discrepancy not a vote");
    }
    for (auto fault : {Fault::Transport, Fault::Protocol, Fault::NoMedia, Fault::Removal,
                       Fault::UnitAttention}) {
        VirtualClock clock;
        Cancellation stop;
        SharedBudget budget({}, clock);
        SimulatedBackend backend(clock);
        backend.fault = fault;
        auto result = probe_cache(backend, identity, extents, 2, budget, clock, stop);
        expect(result.assessment.execution == ProbeExecution::Failed && backend.calls == 1,
               "fatal error not ignored");
    }
    {
        VirtualClock clock;
        Cancellation stop;
        SharedBudget budget({}, clock);
        SimulatedBackend backend(clock);
        stop.cancel();
        auto result = probe_cache(backend, identity, extents, 2, budget, clock, stop);
        expect(result.assessment.execution == ProbeExecution::Cancelled && backend.calls == 0,
               "cancel before I/O");
    }
    {
        VirtualClock clock;
        Cancellation stop;
        SharedBudget budget({}, clock);
        SimulatedBackend backend(clock);
        backend.elapsed_per_read = 15000;
        auto result = probe_cache(backend, identity, extents, 2, budget, clock, stop);
        expect(result.assessment.execution == ProbeExecution::Incomplete && backend.calls == 1 &&
                   budget.status(stop) == ReadError::None,
               "probe time does not poison parent");
    }
    {
        VirtualClock clock;
        Cancellation stop;
        ExtractionPolicy policy;
        policy.maximum_reads = 3;
        SharedBudget budget(policy, clock);
        SimulatedBackend backend(clock);
        probe_cache(backend, identity, extents, 2, budget, clock, stop, {15000, 4096, 1});
        struct Sink final : PcmSink {
            ReadError append(AudioRange, const std::uint8_t *, ByteCount) override {
                return ReadError::None;
            }
        } sink;
        ExtractionSession first(identity, extents[0].audio, policy, {identity}, clock, stop,
                                budget);
        auto a = first.extract(backend, {{100}, {101}}, sink, true);
        ExtractionSession second(identity, extents[0].audio, policy, {identity}, clock, stop,
                                 budget);
        auto b = second.extract(backend, {{110}, {111}}, sink, true);
        ExtractionSession third(identity, extents[0].audio, policy, {identity}, clock, stop,
                                budget);
        auto c = third.extract(backend, {{120}, {121}}, sink, true);
        expect(a.termination == ReadError::None && b.termination == ReadError::None &&
                   c.termination == ReadError::ReadLimit,
               "probe and subsequent tracks share nonrefreshing budget");
        expect(backend.calls == 3 && budget.memory_used().value == 0, "shared extraction cleanup");
    }
    {
        VirtualClock clock;
        Cancellation stop;
        SharedBudget budget({}, clock);
        struct PairStableBackend final : ReadBackend {
            SharedBudget &budget;
            std::uint32_t target_reads{0};
            explicit PairStableBackend(SharedBudget &b) : budget(b) {}
            SectorCount maximum_sectors() const noexcept override {
                return {32};
            }
            ReadResponse read_once(const ReadRequest &r, const Cancellation &) override {
                expect(budget.memory_used().value >= bytes_per_sector * 2,
                       "target reference and active request both charged to shared memory");
                expect(r.cache_epoch == 0, "cross-stage probe never establishes an epoch");
                ReadResponse response;
                response.observation = {r.range, r.identity, r.sequence, r.pass, r.cache_epoch, 0};
                response.pcm = generate_pcm(r.range, 17);
                if (r.range.begin.value == 0 && r.range.end.value == 1) {
                    // Each pair matches internally: X/X, Y/Y, X/X, X/X.
                    if (target_reads / 2 == 1)
                        response.pcm[8] ^= 1;
                    ++target_reads;
                }
                return response;
            }
        } backend(budget);
        auto result = probe_cache(backend, identity, extents, 2, budget, clock, stop);
        expect(result.discrepancy_count == 1 && result.discrepancies[0].lba.value == 0 &&
                   result.discrepancies[0].track_index == 0,
               "cross-stage matching pairs must retain exact discrepancy");
        expect(!result.assessment.clues.matching_pcm && !result.assessment.qualification,
               "cross-stage differences remain diagnostic not qualified");
        expect(budget.memory_used().value == 0, "cross-stage reference released");
    }
    for (auto error : {ReadError::StaleIdentity, ReadError::Cancelled, ReadError::Deadline}) {
        VirtualClock clock;
        Cancellation stop;
        SharedBudget budget({}, clock);
        struct RejectedBackend final : ReadBackend {
            ReadError error;
            explicit RejectedBackend(ReadError e) : error(e) {}
            SectorCount maximum_sectors() const noexcept override {
                return {32};
            }
            bool last_read_dispatched() const noexcept override {
                return false;
            }
            ReadResponse read_once(const ReadRequest &r, const Cancellation &) override {
                ReadResponse response;
                response.error = error;
                response.observation = {r.range, r.identity, r.sequence, r.pass, r.cache_epoch, 0};
                return response;
            }
        } backend(error);
        auto result = probe_cache(backend, identity, extents, 2, budget, clock, stop);
        expect(budget.reads() == 1 && result.assessment.consumed.commands == 0 &&
                   result.assessment.consumed.sectors.value == 0,
               "budget attempt must not fabricate actual dispatch");
        expect(result.assessment.termination == error && budget.memory_used().value == 0,
               "rejection provenance and reference cleanup");
    }
    std::cout << "cache probe contracts passed (17 scenarios)\n";
}
