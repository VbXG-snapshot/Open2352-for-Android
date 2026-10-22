// SPDX-License-Identifier: Apache-2.0
#include "open2352/cache_probe.hpp"
#include "open2352/consensus.hpp"
#include "open2352/extraction.hpp"
#include "open2352/session.hpp"
#include "simulated_backend.hpp"
#include <iostream>
#include <stdexcept>
using namespace open2352;
static void check(bool value, const char *message) {
    if (!value)
        throw std::runtime_error(message);
}
int main() {
    try {
        check(ExtractionPolicy{}.publication_policy == PublicationPolicy::AllowLocalConsistency,
              "default policy");
        check(publication_policy_from_wire(0) == PublicationPolicy::AllowLocalConsistency &&
                  publication_policy_from_wire(1) == PublicationPolicy::RequireQualifiedCache &&
                  !publication_policy_from_wire(2),
              "stable policy IDs / unknown rejection");
        auto invalid_policy = ExtractionPolicy{};
        invalid_policy.publication_policy = static_cast<PublicationPolicy>(2);
        check(invalid_policy.validate() == ReadError::InvalidPolicy,
              "unknown policy accepted by budget");
        check(SectorPositionEvidence{{10}, true, true, RecoveryBasis::LocalObservations}.valid_for(
                  {{10}, {12}}),
              "valid position rejected");
        check(
            !SectorPositionEvidence{{9}, true, false, RecoveryBasis::None}.valid_for({{10}, {12}}),
            "position outside output");
        check(
            !SectorPositionEvidence{{10}, false, true, RecoveryBasis::LocalObservations}.valid_for(
                {{10}, {12}}),
            "resolved without observed");
        std::array<std::uint8_t, bytes_per_sector> a{}, b{};
        b[0] = 1;
        SectorConsensus c;
        c.observe_observation(a.data(), 1, 0);
        c.observe_observation(a.data(), 1, 9);
        check(!c.accepted(PublicationPolicy::AllowLocalConsistency), "duplicate response voted");
        c.observe_observation(a.data(), 2, 0);
        check(c.accepted(PublicationPolicy::AllowLocalConsistency) && !c.accepted(),
              "unknown epoch upgraded");
        c.observe_observation(b.data(), 3, 10);
        check(!c.accepted(PublicationPolicy::AllowLocalConsistency), "2:1 accepted");
        c.observe_observation(a.data(), 4, 11);
        check(c.accepted(PublicationPolicy::AllowLocalConsistency) && !c.accepted(),
              "3:1 / strict separation");
        c.observe_observation(b.data(), 5, 12);
        check(!c.accepted(PublicationPolicy::AllowLocalConsistency), "3:2 accepted");
        SectorConsensus split;
        split.observe_observation(a.data(), 1, 0);
        split.observe_observation(a.data(), 2, 0);
        split.observe_observation(a.data(), 3, 0);
        split.observe_observation(a.data(), 4, 0);
        split.observe_observation(a.data(), 5, 0);
        split.observe_observation(b.data(), 6, 1);
        split.observe_observation(b.data(), 7, 2);
        split.observe_observation(b.data(), 8, 3);
        check(split.accepted(PublicationPolicy::AllowLocalConsistency) && split.accepted(),
              "independent leaders not accepted");
        check(split.winner(PublicationPolicy::AllowLocalConsistency)[0] == 0 &&
                  split.winner()[0] == 1,
              "strict reused local winner");
        ExtractionResult result;
        result.quality = Quality::LocalObservationConsistent;
        result.all_compared = true;
        result.reads = 2;
        check(may_publish(result, PublicationPolicy::AllowLocalConsistency) &&
                  !may_publish(result, PublicationPolicy::RequireQualifiedCache),
              "publication policy separation");
        check(result.bit_perfect == BitPerfect::Unverified &&
                  result.external_verification == ExternalVerification::NotPerformed,
              "stable wrong PCM certified");
        result.quality = Quality::LocallyConsistent;
        check(may_publish(result, PublicationPolicy::RequireQualifiedCache),
              "legacy strict weakened");
        result.termination = ReadError::Cancelled;
        check(!may_publish(result, PublicationPolicy::AllowLocalConsistency), "cancel published");
        CacheAssessment assessment;
        check(assessment.execution == ProbeExecution::NotRun &&
                  !assessment.qualified_for({1, 2, 3, 4}),
              "default assessment qualifies");
        assessment.execution = ProbeExecution::Completed;
        assessment.method_version = 1;
        assessment.identity = {1, 2, 3, 4};
        assessment.clues.matching_pcm = true;
        assessment.clues.timing_samples = 9;
        check(!assessment.qualified_for({1, 2, 3, 4}), "timing/PCM qualified");
        assessment.qualification =
            CacheEvaluation{{1, 2, 3, 4}, CacheState::EvaluatedNonCaching, 1, {0}, {0}};
        check(assessment.qualified_for({1, 2, 3, 4}) && !assessment.qualified_for({1, 2, 3, 5}),
              "session binding");
        test_support::VirtualClock clock;
        SharedBudget budget(ExtractionPolicy{}, clock);
        Cancellation cancellation;
        ReadSession session({1, 2, 3, 4}, {{0}, {10}}, budget, cancellation);
        test_support::SimulatedBackend backend(clock);
        backend.fault = test_support::Fault::Short;
        auto failed = session.read_once(backend, {{0}, {1}});
        check(failed.observation_sequence == 0 && session.successful_observations() == 0,
              "failed observation counted");
        backend.fault = test_support::Fault::None;
        auto successful = session.read_once(backend, {{0}, {1}});
        check(successful.observation.sequence == 2 && successful.observation_sequence == 1 &&
                  session.successful_observations() == 1,
              "command and observation sequence conflated");
        budget.release(successful.memory_charge);
        struct Sink final : PcmSink {
            std::vector<std::uint8_t> bytes;
            std::vector<SectorPositionEvidence> positions;
            void position_evidence(SectorPositionEvidence value) noexcept override {
                positions.push_back(value);
            }
            ReadError append(AudioRange, const std::uint8_t *pcm, ByteCount size) override {
                bytes.insert(bytes.end(), pcm, pcm + size.value);
                return ReadError::None;
            }
        };
        // Catches the old unknown-cache zero-I/O gate and strict-only scheduler votes.
        for (const bool strict : {false, true}) {
            test_support::VirtualClock time;
            Cancellation stop;
            test_support::SimulatedBackend drive(time);
            Sink sink;
            ExtractionPolicy policy;
            if (strict)
                policy.publication_policy = PublicationPolicy::RequireQualifiedCache;
            ExtractionSession extraction({1, 2, 3, 4}, {{0}, {200}}, policy, {}, time, stop);
            const auto output = extraction.extract(drive, {{20}, {53}}, sink);
            check(strict ? (drive.calls == 0 && sink.bytes.empty() &&
                            output.quality == Quality::Uncertain)
                         : (output.quality == Quality::LocalObservationConsistent &&
                            output.all_compared &&
                            sink.bytes == test_support::generate_pcm({{20}, {53}}, 17)),
                  "unknown cache default/strict extraction behavior");
        }
        {
            test_support::VirtualClock time;
            Cancellation stop;
            ExtractionPolicy policy;
            SharedBudget task(policy, time);
            test_support::SimulatedBackend drive(time);
            Sink sink;
            CacheAssessment probe;
            probe.identity = {1, 2, 3, 4};
            probe.execution = ProbeExecution::Completed;
            probe.suggested_strategy = CacheStrategy::HeuristicRemoteRead;
            ExtractionSession extraction({1, 2, 3, 4}, {{0}, {1000}}, policy, probe, time, stop,
                                         task);
            const auto output = extraction.extract(drive, {{400}, {560}}, sink);
            check(output.quality == Quality::LocalObservationConsistent &&
                      !output.cache_qualified_output,
                  "heuristic must never qualify output");
            check(output.heuristic_commands > 0 && output.heuristic_commands <= 4 &&
                      output.heuristic_sectors <= 128 && output.reads == drive.calls,
                  "bounded real window/pass heuristic I/O must consume shared budget");
            for (const auto &request : drive.requests)
                if (request.range.end.value <= 368 || request.range.begin.value >= 592)
                    check(request.cache_epoch == 0, "remote heuristic generated epoch");
        }
        // Unknown cache follows the SAME local recovery engine, not fast fallback.
        for (const auto fault : {test_support::Fault::FlipOnce, test_support::Fault::FixedOffset}) {
            test_support::VirtualClock time;
            Cancellation stop;
            test_support::SimulatedBackend drive(time);
            Sink sink;
            drive.fault = fault;
            drive.flip_byte = 6 * bytes_per_sector + 8;
            ExtractionSession extraction({1, 2, 3, 4}, {{0}, {200}}, ExtractionPolicy{},
                                         CacheEvaluation{}, time, stop);
            const auto output = extraction.extract(drive, {{20}, {53}}, sink);
            check(sink.positions.size() == 33 && sink.positions.front().lba.value == 20 &&
                      sink.positions.back().lba.value == 52,
                  "exact output position provenance missing");
            check(output.quality == Quality::LocalObservationConsistent &&
                      output.bit_perfect == BitPerfect::Unverified,
                  "unknown-cache recovery/stable-wrong upgraded");
            if (fault == test_support::Fault::FlipOnce)
                check(output.consistency == LocalConsistency::RecoveredByLocalConsensus &&
                          output.observed_conflict &&
                          output.recovery_basis == RecoveryBasis::LocalObservations &&
                          sink.bytes == test_support::generate_pcm({{20}, {53}}, 17),
                      "unknown transient not recovered");
            else
                check(output.consistency == LocalConsistency::NoObservedDiscrepancy &&
                          sink.bytes != test_support::generate_pcm({{20}, {53}}, 17),
                      "stable wrong limitation hidden");
        }
        // Qualification may disappear in central windows then return near the edge.
        {
            test_support::VirtualClock time;
            Cancellation stop;
            test_support::SimulatedBackend drive(time);
            Sink sink;
            ExtractionPolicy policy;
            policy.maximum_window_blocks = 2;
            ExtractionSession extraction(
                {1, 2, 3, 4}, {{0}, {200}}, policy,
                CacheEvaluation{{1, 2, 3, 4}, CacheState::EvaluatedEviction, 1, {8}, {60}}, time,
                stop);
            const auto output = extraction.extract(drive, {{20}, {180}}, sink);
            bool qualified = false, unknown = false;
            for (const auto &event : output.diagnostics)
                if (event.mapped) {
                    qualified |= event.evidence != IndependenceEvidence::Unknown;
                    unknown |= event.evidence == IndependenceEvidence::Unknown;
                }
            check(qualified && unknown && output.quality == Quality::LocalObservationConsistent &&
                      !output.cache_qualified_output &&
                      sink.bytes == test_support::generate_pcm({{20}, {180}}, 17),
                  "mixed window qualification upgraded or rejected local output");
        }
        for (const auto fault :
             {test_support::Fault::None, test_support::Fault::Transport,
              test_support::Fault::Cancel, test_support::Fault::Deadline,
              test_support::Fault::Medium, test_support::Fault::Short, test_support::Fault::Timeout,
              test_support::Fault::UnitAttention, test_support::Fault::Removal}) {
            test_support::VirtualClock time;
            Cancellation stop;
            ExtractionPolicy policy;
            SharedBudget task(policy, time);
            Sink sink;
            struct RemoteFault final : ReadBackend {
                test_support::SimulatedBackend drive;
                test_support::Fault fault;
                RemoteFault(test_support::VirtualClock &clock, test_support::Fault f)
                    : drive(clock), fault(f) {}
                SectorCount maximum_sectors() const noexcept override {
                    return {24};
                }
                ReadResponse read_once(const ReadRequest &request,
                                       const Cancellation &cancel) override {
                    drive.fault = request.range.end.value < 368 ? fault : test_support::Fault::None;
                    return drive.read_once(request, cancel);
                }
            } drive(time, fault);
            drive.drive.cancel_signal = &stop;
            CacheAssessment probe;
            probe.identity = {1, 2, 3, 4};
            probe.execution = ProbeExecution::Completed;
            probe.suggested_strategy = CacheStrategy::HeuristicRemoteRead;
            ExtractionSession extraction({1, 2, 3, 4}, {{0}, {1000}}, policy, probe, time, stop,
                                         task);
            const auto output = extraction.extract(drive, {{400}, {416}}, sink);
            if (fault != test_support::Fault::None)
                check(output.termination != ReadError::None && sink.bytes.empty() &&
                          !may_publish(output, policy.publication_policy),
                      "remote fatal/late/cancel failure ignored");
            check(task.memory_used().value == 0, "remote failure memory leaked");
            if (fault != test_support::Fault::None) {
                check(drive.drive.calls == 2 && output.heuristic_commands == 1 && output.reads == 2,
                      "failed remote dispatched a following target or lost budget");
                for (const auto &request : drive.drive.requests)
                    check(request.cache_epoch == 0, "failed remote fabricated qualified epoch");
            }
        }
        // Tiny legal audio must skip remote work, not fabricate cache qualification.
        {
            test_support::VirtualClock time;
            Cancellation stop;
            ExtractionPolicy policy;
            SharedBudget task(policy, time);
            test_support::SimulatedBackend drive(time);
            Sink sink;
            CacheAssessment probe;
            probe.identity = {1, 2, 3, 4};
            probe.execution = ProbeExecution::Completed;
            probe.suggested_strategy = CacheStrategy::HeuristicRemoteRead;
            ExtractionSession extraction({1, 2, 3, 4}, {{0}, {32}}, policy, probe, time, stop,
                                         task);
            const auto output = extraction.extract(drive, {{8}, {24}}, sink);
            check(output.quality == Quality::LocalObservationConsistent &&
                      output.heuristic_skipped == 1 && output.heuristic_commands == 0 &&
                      output.heuristic_sectors == 0,
                  "legal-space shortage not truthful");
        }
        // One real probe command + A + two remote commands + B + local conflict recovery,
        // then a new track on the SAME ledger. Each boundary has literal counts.
        for (unsigned scenario : {2U, 3U, 4U, 5U, 6U, 7U, 8U, 9U, 10U, 11U}) {
            const auto limit = scenario == 6    ? 7U
                               : scenario == 11 ? 6U
                               : scenario < 6   ? scenario
                                                : 65536U;
            test_support::VirtualClock time;
            Cancellation stop;
            ExtractionPolicy policy;
            policy.maximum_reads = limit;
            if (scenario == 7)
                policy.maximum_local_recoveries = 1;
            if (scenario == 8) {
                policy.total_time_ms = 3;
                policy.local_recovery_time_ms = 3;
            }
            if (scenario == 9)
                policy.local_recovery_time_ms = 2;
            SharedBudget task(policy, time);
            Sink sink;
            struct Combined final : ReadBackend {
                test_support::SimulatedBackend drive;
                unsigned targets = 0;
                unsigned scenario = 0;
                SharedBudget *budget = nullptr;
                std::uint64_t retained = 0;
                explicit Combined(test_support::VirtualClock &clock) : drive(clock) {}
                SectorCount maximum_sectors() const noexcept override {
                    return {24};
                }
                ReadResponse read_once(const ReadRequest &request,
                                       const Cancellation &stop) override {
                    if (scenario == 10 && drive.calls == 2) {
                        check(budget->memory_used().value > 24 * bytes_per_sector,
                              "remote did not overlap retained target memory");
                        const auto slack = 32ULL * 1024 * 1024 - budget->memory_used().value;
                        check(budget->reserve({slack}), "retained remote memory fixture reserve");
                        retained = slack;
                        throw std::bad_alloc();
                    }
                    if ((scenario == 8 || scenario == 9) && drive.calls == 2) {
                        check(request.deadline.milliseconds == 3,
                              "remote failed inherited parent/local deadline");
                        drive.clock.time = request.deadline.milliseconds;
                    }
                    auto response = drive.read_once(request, stop);
                    if (request.range.begin.value <= 405 && request.range.end.value > 405 &&
                        ++targets == 1)
                        response.pcm[static_cast<std::size_t>(405 - request.range.begin.value) *
                                         bytes_per_sector +
                                     8] ^= 1;
                    return response;
                }
            } drive(time);
            drive.scenario = scenario;
            drive.budget = &task;
            if (scenario == 8 || scenario == 9)
                drive.drive.elapsed_per_read = 1;
            const ProbeAudioExtent extent{{{0}, {1000}}, 1};
            const auto probe =
                probe_cache(drive, {1, 2, 3, 4}, &extent, 1, task, time, stop, {15000, 4096, 1});
            auto assessment = probe.assessment;
            assessment.suggested_strategy = CacheStrategy::HeuristicRemoteRead;
            ExtractionSession first({1, 2, 3, 4}, extent.audio, policy, assessment, time, stop,
                                    task);
            const auto result = first.extract(drive, {{400}, {416}}, sink);
            if (scenario > 6 && scenario != 11) {
                const auto expected = scenario == 7    ? ReadError::RecoveryLimit
                                      : scenario == 10 ? ReadError::MemoryLimit
                                                       : ReadError::Deadline;
                const auto commands = scenario == 7 ? 6U : scenario == 10 ? 2U : 3U;
                check(result.termination == expected && drive.drive.calls == commands,
                      "combined recovery/deadline/remote memory boundary changed");
                check(task.memory_used().value == drive.retained,
                      "combined remote memory baseline leaked");
                if (drive.retained)
                    task.release({drive.retained});
                if (scenario == 7) {
                    ExtractionSession next({1, 2, 3, 4}, extent.audio, policy, assessment, time,
                                           stop, task);
                    drive.targets = 0;
                    const auto again = next.extract(drive, {{400}, {416}}, sink);
                    check(again.termination == ReadError::RecoveryLimit && task.recoveries() == 1,
                          "next track refreshed recovery allowance");
                }
                continue;
            }
            std::cout << "combined limit=" << limit
                      << " error=" << static_cast<unsigned>(result.termination)
                      << " calls=" << drive.drive.calls << " reads=" << task.reads() << '\n';
            check((limit < 7 ? result.termination == ReadError::ReadLimit
                             : result.termination == ReadError::None) &&
                      drive.drive.calls == limit && task.reads() == limit,
                  "combined probe remote recovery read allowance reset");
            const auto before = drive.drive.calls;
            ExtractionSession next({1, 2, 3, 4}, extent.audio, policy, assessment, time, stop,
                                   task);
            const auto next_result = next.extract(drive, {{600}, {616}}, sink);
            check(next_result.termination == ReadError::ReadLimit && drive.drive.calls == before &&
                      task.memory_used().value == 0,
                  "next track refreshed exhausted shared allowance");
            for (const auto &request : drive.drive.requests)
                check(request.cache_epoch == 0, "combined ledger minted epoch");
        }
        std::cout << "PASS evidence contracts (policy, dual support, assessment, successful "
                     "observations)\n";
        return 0;
    } catch (const std::exception &error) {
        std::cerr << "FAIL " << error.what() << '\n';
        return 1;
    }
}
