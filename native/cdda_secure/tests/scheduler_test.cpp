// SPDX-License-Identifier: Apache-2.0
#include "open2352/extraction.hpp"
#include "simulated_backend.hpp"
#include <cstring>
#include <iostream>
#include <stdexcept>
using namespace open2352;
using namespace test_support;
struct Sink final : PcmSink {
    std::vector<std::uint8_t> bytes;
    ReadError append(AudioRange, const std::uint8_t *pcm, ByteCount size) override {
        bytes.insert(bytes.end(), pcm, pcm + size.value);
        return ReadError::None;
    }
};
namespace {
Cancellation *loop_signal = nullptr;
std::size_t loop_calls = 0, cancel_at = 0;
const char *named_site = nullptr;
std::size_t named_hits = 0, after_signal = 0;
std::uint32_t calls_at_signal = 0;
SimulatedBackend *observed_drive = nullptr;
void loop_checkpoint(const char *site) noexcept {
    if (loop_signal && loop_signal->requested())
        ++after_signal;
    if (named_site && std::strcmp(named_site, site) == 0) {
        ++named_hits;
        if (named_hits == 1 && loop_signal) {
            calls_at_signal = observed_drive ? observed_drive->calls : 0;
            loop_signal->cancel();
        }
    }
    if (++loop_calls == cancel_at && loop_signal)
        loop_signal->cancel();
}
} // namespace
bool fail_owned_construction = false;
void owned_construction_checkpoint() {
    if (fail_owned_construction)
        throw std::bad_alloc();
}
#define OPEN2352_WINDOW_CONSTRUCTION() owned_construction_checkpoint()
#define OPEN2352_SCHEDULER_CHECKPOINT(site) loop_checkpoint(site)
#include "../src/scheduler.cpp"
int main(int argc, char **argv) {
    try {
        if (argc != 2)
            throw std::runtime_error("case required");
        const std::string name = argv[1];
        if (name == "TELEMETRY") {
            VirtualClock time;
            Cancellation stop;
            ExtractionPolicy policy;
            SimulatedBackend drive(time);
            struct TelemetrySink final : PcmSink {
                std::uint32_t facts{0};
                bool wants_candidate_diagnostics() const noexcept override { return true; }
                void candidate_diagnostic(Lba lba, const SectorConsensus::Support &support,
                                          std::uint32_t observations, std::uint32_t epochs,
                                          bool seam_present) noexcept override {
                    if (lba.value >= 20 && lba.value < 36 && support.count == 1 &&
                        support.observations[0] == 2 && support.epochs[0] == 0 &&
                        support.accepted && (lba.value == 20 ? !seam_present :
                            seam_present && observations >= 2 && epochs == 0)) ++facts;
                }
                ReadError append(AudioRange, const std::uint8_t *, ByteCount) override {
                    return ReadError::None;
                }
            } sink;
            ExtractionSession session({1, 2, 3, 4}, {{0}, {200}}, policy,
                                      CacheEvaluation{{1, 2, 3, 4}}, time, stop);
            const auto result = session.extract(drive, {{20}, {36}}, sink);
            if (!may_publish(result, policy.publication_policy) || sink.facts != 16)
                throw std::runtime_error("native candidate/selected seam telemetry missing or invented");
            return 0;
        }
        if (name == "TASK4_FAILED_OBSERVATIONS") {
            VirtualClock time;
            Cancellation stop;
            ExtractionPolicy policy;
            policy.maximum_reads_per_sector = 2;
            SimulatedBackend drive(time);
            drive.fault = Fault::FlipOnce;
            drive.flip_byte = 6 * bytes_per_sector + 8;
            struct PositionSink final : PcmSink {
                bool observed{false};
                ReadError append(AudioRange, const std::uint8_t *, ByteCount) override {
                    return ReadError::None;
                }
                void observed_position_evidence(SectorPositionEvidence fact) noexcept override {
                    observed = observed || fact.observed;
                }
            } sink;
            ExtractionSession session({1, 2, 3, 4}, {{0}, {200}}, policy,
                                      CacheEvaluation{{1, 2, 3, 4}}, time, stop);
            const auto result = session.extract(drive, {{20}, {36}}, sink);
            if (may_publish(result, policy.publication_policy))
                throw std::runtime_error("persistent conflict was published");
            if (!sink.observed)
                throw std::runtime_error("failed track lost observed conflict positions");
            return 0;
        }
        if (name == "REVIEW_SELECTED_PAIR" || name == "REVIEW_CARRIED_PREFIX") {
            VirtualClock time;
            Cancellation stop;
            ExtractionPolicy policy;
            SharedBudget budget(policy, time);
            SimulatedBackend drive(time);
            Sink sink;
            ExtractionResult result;
            bool candidate = true;
            const DeviceIdentity device{1, 2, 3, 4};
            ReadSession reader(device, {{0}, {200}}, budget, stop);
            CacheReader cache(device, {{0}, {200}}, reader, budget, stop, time);
            CacheEvaluation evaluation{device, CacheState::EvaluatedNonCaching, 1};
            auto owner = std::make_unique<Window>(budget, result.diagnostics, stop);
            auto &w = *owner;
            w.range = {{20}, {22}};
            const auto pcm = generate_pcm(w.range, 17);
            auto alternative = pcm;
            alternative[bytes_per_sector - 4] ^= 1;
            Scheduling scheduler{
                w,          budget,       stop,   time,   policy,    {{0}, {200}},
                evaluation, cache,        device, result, candidate, drive,
                sink,       {{20}, {23}}, false,  24,     16,        CacheStrategy::None};
            for (unsigned i = 0; i < 2; ++i) {
                for (unsigned vote = 1; vote <= 3; ++vote)
                    w.sectors[i].observe_observation(pcm.data() + i * bytes_per_sector, vote, vote);
                w.deadlines[i] = 30000;
            }
            for (unsigned i = 0; i < 2; ++i) {
                auto &o = w.observations[w.count++];
                o.response.pcm = pcm;
                o.response.observation.requested_range = w.range;
                o.response.observation_sequence = 20 + i;
                o.epoch = 20 + i;
            }
            if (name == "REVIEW_SELECTED_PAIR") {
                // Left local winner differs from accepted strict winner; right agrees.
                for (unsigned vote = 4; vote <= 8; ++vote)
                    w.sectors[0].observe_observation(alternative.data(), vote, 0);
                if (!w.sectors[0].accepted() || !w.sectors[0].accepted(policy.publication_policy) ||
                    w.sectors[0].winner() == w.sectors[0].winner(policy.publication_policy))
                    throw std::runtime_error("split winner fixture invalid");
                if (scheduler.position_qualified(21))
                    throw std::runtime_error(
                        "strict-only pair qualified actual selected local pair");
            } else {
                if (!scheduler.position_qualified(21))
                    throw std::runtime_error("initial qualified pair missing");
                Scheduling::Prefill batch;
                batch.count = 2;
                batch.blocks[0] = {{20}, {21}};
                batch.blocks[1] = {{21}, {22}};
                if (scheduler.publish_tail(22, batch) || w.range.begin.value != 21)
                    throw std::runtime_error("real tail compaction failed");
                if (!scheduler.position_qualified(21))
                    throw std::runtime_error("unchanged carried prefix lost qualification");
                // Recovery changes selected first-sector prefix after real compaction.
                auto changed = generate_pcm({{21}, {22}}, 17);
                changed[0] ^= 1;
                w.sectors[0] = SectorConsensus{};
                for (unsigned vote = 1; vote <= 3; ++vote)
                    w.sectors[0].observe_observation(changed.data(), vote, vote);
                if (scheduler.position_qualified(21))
                    throw std::runtime_error(
                        "stale carried seam qualified changed selected prefix");
            }
            return 0;
        }
        if (name == "REVIEW_POSITION_SEAM") {
            VirtualClock time;
            Cancellation stop;
            ExtractionPolicy policy;
            SharedBudget budget(policy, time);
            SimulatedBackend drive(time);
            Sink output;
            struct EvidenceSink final : PcmSink {
                std::vector<SectorPositionEvidence> facts;
                ReadError append(AudioRange, const std::uint8_t *, ByteCount) override {
                    return ReadError::None;
                }
                void position_evidence(SectorPositionEvidence fact) noexcept override {
                    facts.push_back(fact);
                }
            } sink;
            ExtractionResult result;
            bool candidate = true;
            const DeviceIdentity device{1, 2, 3, 4};
            ReadSession reader(device, {{0}, {200}}, budget, stop);
            CacheReader cache(device, {{0}, {200}}, reader, budget, stop, time);
            CacheEvaluation evaluation{device, CacheState::EvaluatedNonCaching, 1};
            auto owner = std::make_unique<Window>(budget, result.diagnostics, stop);
            auto &window = *owner;
            window.range = {{20}, {22}};
            const auto pcm = generate_pcm(window.range, 17);
            for (unsigned i = 0; i < 2; ++i) {
                std::array<std::uint8_t, bytes_per_sector> wrong{};
                for (unsigned vote = 1; vote <= 3; ++vote)
                    window.sectors[i].observe_observation(pcm.data() + i * bytes_per_sector, vote,
                                                          vote);
                window.sectors[i].observe_observation(wrong.data(), 4, 4);
                window.deadlines[i] = 30000;
            }
            // Two true joint responses, but neither qualified: separate qualified
            // sector votes cannot manufacture a qualified joint seam.
            for (unsigned i = 0; i < 2; ++i) {
                auto &o = window.observations[window.count++];
                o.response.pcm = pcm;
                o.response.observation.requested_range = window.range;
                o.response.observation_sequence = 10 + i;
            }
            Scheduling scheduler{
                window,     budget,       stop,   time,   policy,    {{0}, {200}},
                evaluation, cache,        device, result, candidate, drive,
                sink,       window.range, false,  24,     16,        CacheStrategy::None};
            // Each side can have independent local support, yet no response
            // jointly covers the seam: scheduler must reject that seam.
            auto saved_left = window.observations[0].response.pcm;
            auto saved_right = window.observations[1].response.pcm;
            window.observations[0].response.pcm.resize(bytes_per_sector);
            window.observations[1].response.pcm.resize(bytes_per_sector);
            window.observations[1].response.observation.requested_range = {{21}, {22}};
            if (scheduler.seam_ok(21))
                throw std::runtime_error("independent sides manufactured joint seam");
            window.observations[0].response.pcm = std::move(saved_left);
            window.observations[1].response.pcm = std::move(saved_right);
            window.observations[1].response.observation.requested_range = window.range;
            window.observations[1].response.observation_sequence = 10;
            if (scheduler.seam_ok(21))
                throw std::runtime_error("duplicate joint slice counted twice");
            window.observations[1].response.observation_sequence = 11;
            // Guard-only new candidates are contradictions, never target votes.
            SectorConsensus guards;
            guards.observe(pcm.data(), 0);
            guards.observe(pcm.data(), 0);
            if (guards.accepted(PublicationPolicy::AllowLocalConsistency))
                throw std::runtime_error("guard-only observations manufactured target votes");
            if (!scheduler.seam_ok(21) ||
                scheduler.seam_ok(21, PublicationPolicy::RequireQualifiedCache))
                throw std::runtime_error("fixture lacks local-only joint seam");
            if (scheduler.assemble_output())
                throw std::runtime_error("local seam assembly rejected");
            Scheduling::Prefill batch;
            batch.count = 1;
            batch.blocks[0] = window.range;
            if (scheduler.publish_tail(22, batch))
                throw std::runtime_error("local seam staging rejected");
            if (result.cache_qualified_output || sink.facts.size() != 2 ||
                sink.facts[0].basis != RecoveryBasis::LocalObservations ||
                sink.facts[1].basis != RecoveryBasis::LocalObservations)
                throw std::runtime_error(
                    "qualified sector winners upgraded unqualified position seam");
            return 0;
        }
        if (name == "REVIEW_POLICY") {
            for (unsigned endpoint = 0; endpoint < 15; ++endpoint) {
                ExtractionPolicy policy;
                switch (endpoint) {
                case 0:
                    policy.maximum_window_blocks = 0;
                    break;
                case 1:
                    policy.maximum_window_blocks = 1;
                    break;
                case 2:
                    policy.maximum_window_blocks = 9;
                    break;
                case 3:
                    policy.publication_policy = static_cast<PublicationPolicy>(2);
                    break;
                case 4:
                    policy.maximum_reads = 0;
                    break;
                case 5:
                    policy.maximum_reads = 65537;
                    break;
                case 6:
                    policy.maximum_reads_per_sector = 9;
                    break;
                case 7:
                    policy.maximum_local_recoveries = 1025;
                    break;
                case 8:
                    policy.total_time_ms = 3600001;
                    break;
                case 9:
                    policy.local_recovery_time_ms = 30001;
                    break;
                case 10:
                    policy.maximum_memory = {32ULL * 1024 * 1024 + 1};
                    break;
                case 11:
                    policy.alignment_window = {1177};
                    break;
                case 12:
                    policy.cancellation_check_frames = 4097;
                    break;
                case 13:
                    policy.maximum_candidates = 5;
                    break;
                default:
                    policy.total_time_ms = 1;
                    break;
                }
                for (unsigned constructor = 0; constructor < 3; ++constructor) {
                    VirtualClock time;
                    Cancellation stop;
                    SharedBudget task({}, time);
                    if (!task.reserve({64}))
                        throw std::runtime_error("test baseline reservation");
                    SimulatedBackend drive(time);
                    Sink output;
                    const DeviceIdentity device{1, 2, 3, 4};
                    CacheEvaluation evaluation{device, CacheState::EvaluatedNonCaching, 1};
                    CacheAssessment assessment;
                    assessment.identity = device;
                    assessment.execution = ProbeExecution::Completed;
                    std::unique_ptr<ExtractionSession> extraction;
                    if (constructor == 0)
                        extraction = std::make_unique<ExtractionSession>(
                            device, AudioRange{{0}, {200}}, policy, evaluation, time, stop);
                    else if (constructor == 1)
                        extraction = std::make_unique<ExtractionSession>(
                            device, AudioRange{{0}, {200}}, policy, evaluation, time, stop, task);
                    else
                        extraction = std::make_unique<ExtractionSession>(
                            device, AudioRange{{0}, {200}}, policy, assessment, time, stop, task);
                    const auto result = extraction->extract(drive, {{20}, {36}}, output);
                    if (result.termination != ReadError::InvalidPolicy || drive.calls ||
                        !output.bytes.empty() || task.memory_used().value != 64 || task.reads())
                        throw std::runtime_error(
                            "session policy bypass endpoint=" + std::to_string(endpoint) +
                            " constructor=" + std::to_string(constructor));
                    task.release({64});
                }
            }
            return 0;
        }
        if (name == "INVALID_WINDOW_ONE") {
            VirtualClock clock;
            Cancellation stop;
            SimulatedBackend backend(clock);
            Sink sink;
            ExtractionPolicy policy;
            policy.maximum_window_blocks = 1;
            const DeviceIdentity device{1, 2, 3, 4};
            ExtractionSession session(device, {{0}, {400}}, policy,
                                      {device, CacheState::EvaluatedNonCaching, 1}, clock, stop);
            const auto result = session.extract(backend, {{20}, {340}}, sink);
            if (policy.validate() != ReadError::InvalidPolicy ||
                result.termination != ReadError::InvalidPolicy || backend.calls ||
                !sink.bytes.empty() || session.memory_used().value)
                throw std::runtime_error("one-block policy must reject before I/O");
            return 0;
        }
        if (name == "TOTAL_WINDOW" || name == "TOTAL_WINDOW_TWO") {
            VirtualClock time;
            Cancellation stop;
            struct WindowSink final : PcmSink {
                std::int64_t committed{20};
                std::vector<std::uint8_t> bytes;
                ReadError append(AudioRange range, const std::uint8_t *pcm,
                                 ByteCount size) override {
                    if (range.begin.value != committed)
                        throw std::runtime_error("noncontiguous publication");
                    if (bytes.empty() && range.end.value != 340 &&
                        (range.end.value - range.begin.value) % 16 != 0)
                        throw std::runtime_error("full payload tail was not retained");
                    committed = range.end.value;
                    bytes.insert(bytes.end(), pcm, pcm + size.value);
                    return ReadError::None;
                }
            } output;
            struct WindowBackend final : ReadBackend {
                SimulatedBackend drive;
                WindowSink &output;
                std::int64_t maximum_live{0};
                WindowBackend(VirtualClock &clock, WindowSink &sink) : drive(clock), output(sink) {}
                SectorCount maximum_sectors() const noexcept override {
                    return {24};
                }
                ReadResponse read_once(const ReadRequest &request,
                                       const Cancellation &cancel) override {
                    if (request.pass == 0 && !output.bytes.empty() &&
                        drive.requests.back().pass == 1 &&
                        request.range.begin.value + 4 - output.committed != 16)
                        throw std::runtime_error("second window did not retain full payload block");
                    if (request.pass == 0)
                        maximum_live =
                            std::max(maximum_live, request.range.end.value - 4 - output.committed);
                    return drive.read_once(request, cancel);
                }
            } drive(time, output);
            ExtractionPolicy policy;
            policy.maximum_window_blocks = name == "TOTAL_WINDOW_TWO" ? 2 : 8;
            const DeviceIdentity device{1, 2, 3, 4};
            ExtractionSession session(device, {{0}, {400}}, policy,
                                      {device, CacheState::EvaluatedNonCaching, 1}, time, stop);
            const auto result = session.extract(drive, {{20}, {340}}, output);
            if (drive.maximum_live > static_cast<std::int64_t>(policy.maximum_window_blocks) * 16)
                throw std::runtime_error("retained tail exceeds TOTAL configured window");
            if (result.quality != Quality::LocallyConsistent ||
                output.bytes != generate_pcm({{20}, {340}}, 17) || session.memory_used().value)
                throw std::runtime_error("bounded window failed contiguous progress/seam/cleanup");
            std::cout << "PASS " << name << " maximum_live_sectors=" << drive.maximum_live << '\n';
            return 0;
        }
        if (name == "OWNED_CONSTRUCTION") {
            VirtualClock time;
            Cancellation stop;
            SimulatedBackend drive(time);
            Sink output;
            const DeviceIdentity device{1, 2, 3, 4};
            ExtractionSession extract(device, {{0}, {200}}, {},
                                      {device, CacheState::EvaluatedNonCaching, 1}, time, stop);
            fail_owned_construction = true;
            const auto result = extract.extract(drive, {{20}, {53}}, output);
            fail_owned_construction = false;
            if (result.termination != ReadError::MemoryLimit || drive.calls ||
                !output.bytes.empty() || extract.memory_used().value)
                throw std::runtime_error("owned partial Window construction failure not contained");
            return 0;
        }
        if (name == "NAMED_CANCEL") {
            const char *sites[]{"region-record",       "region-merge",        "region-retire",
                                "region-retire-shift", "diagnostic-attempts", "deadline-init",
                                "deadline-scan",       "attempt-scan",        "attempt-increment",
                                "resolved-sector",     "covered-scan",        "initial-shrink"};
            for (const auto site : sites) {
                VirtualClock time;
                Cancellation stop;
                SimulatedBackend drive(time);
                Sink output;
                drive.multiple_flips_once = true;
                if (std::strcmp(site, "region-merge") == 0)
                    drive.many_flips_once = true;
                if (std::strcmp(site, "initial-shrink") == 0) {
                    drive.adjacent_flips_once = false;
                    drive.fault = Fault::Medium;
                    drive.fail_above_sectors = 12;
                }
                loop_signal = &stop;
                observed_drive = &drive;
                named_site = site;
                named_hits = after_signal = loop_calls = cancel_at = 0;
                const DeviceIdentity device{1, 2, 3, 4};
                ExtractionSession extract(device, {{0}, {200}}, {},
                                          {device, CacheState::EvaluatedNonCaching, 1}, time, stop);
                struct InitialShort final : ReadBackend {
                    SimulatedBackend &drive;
                    explicit InitialShort(SimulatedBackend &value) : drive(value) {}
                    SectorCount maximum_sectors() const noexcept override {
                        return drive.maximum_sectors();
                    }
                    ReadResponse read_once(const ReadRequest &request,
                                           const Cancellation &cancel) override {
                        auto response = drive.read_once(request, cancel);
                        if (drive.calls <= 2)
                            response.error = ReadError::ShortRead;
                        return response;
                    }
                } short_drive(drive);
                const bool retirement_shift = std::strcmp(site, "region-retire-shift") == 0;
                if (retirement_shift)
                    drive.multiple_flips_once = false;
                const auto result =
                    extract.extract(retirement_shift ? static_cast<ReadBackend &>(short_drive)
                                                     : static_cast<ReadBackend &>(drive),
                                    {{20}, {53}}, output);
                if (!named_hits)
                    throw std::runtime_error(std::string("missing named cancellation site: ") +
                                             site);
                if (result.termination != ReadError::Cancelled ||
                    result.quality != Quality::Cancelled || !output.bytes.empty() ||
                    extract.memory_used().value || drive.calls != calls_at_signal)
                    throw std::runtime_error(
                        std::string("named cancellation published/dispatched/leaked: ") + site);
                if (after_signal > 3)
                    throw std::runtime_error("named cancellation checkpoint interval exceeded");
                std::cout << "site=" << site << " hits=" << named_hits
                          << " after_signal=" << after_signal << '\n';
            }
            named_site = nullptr;
            loop_signal = nullptr;
            observed_drive = nullptr;
            return 0;
        }
        if (name == "LOOP_CANCEL") {
            for (std::size_t ordinal = 1; ordinal <= 2000; ++ordinal) {
                VirtualClock time;
                Cancellation stop;
                SimulatedBackend drive(time);
                Sink output;
                loop_signal = &stop;
                loop_calls = 0;
                cancel_at = ordinal;
                const DeviceIdentity device{1, 2, 3, 4};
                ExtractionSession extract(device, {{0}, {200}}, {},
                                          {device, CacheState::EvaluatedNonCaching, 1}, time, stop);
                const auto result = extract.extract(drive, {{20}, {53}}, output);
                if (loop_calls == 0)
                    throw std::runtime_error("fixed scheduler loops lack cancellation tokens");
                if (stop.requested() && loop_calls > ordinal + 1)
                    throw std::runtime_error(
                        "cancellation exceeded one checkpoint interval ordinal=" +
                        std::to_string(ordinal) + " calls=" + std::to_string(loop_calls));
                if (stop.requested() && (result.termination != ReadError::Cancelled ||
                                         extract.memory_used().value != 0))
                    throw std::runtime_error("loop cancellation ignored or leaked");
                if (!stop.requested())
                    break;
            }
            loop_signal = nullptr;
            cancel_at = 0;
            std::cout << "PASS LOOP_CANCEL\n";
            return 0;
        }
        VirtualClock clock;
        Cancellation cancellation;
        ExtractionPolicy policy;
        const DeviceIdentity identity{1, 2, 3, 4};
        CacheEvaluation evaluation{identity, CacheState::EvaluatedNonCaching, 1};
        SimulatedBackend backend(clock);
        const AudioRange audio{{0}, {200}};
        const AudioRange track{{20}, {name == "EXTENDED" ? 36 : name == "WINDOW_EIGHT" ? 180 : 53}};
        Sink sink;
        if (name == "WINDOW_TWO")
            policy.maximum_window_blocks = 2;
        if (name == "WINDOW_TERMINAL")
            backend.terminal_at_call = 2;
        if (name == "WINDOW_UNRESOLVED")
            backend.short_from_lba = 47;
        if (name == "WINDOW_CANCEL") {
            backend.cancel_signal = &cancellation;
            backend.cancel_at_call = 2;
        }
        if (name == "WINDOW_DEADLINE") {
            policy.total_time_ms = 3;
            policy.local_recovery_time_ms = 3;
            backend.elapsed_per_read = 2;
        }
        if (name == "WINDOW_MINIMUM_TWO")
            policy.maximum_window_blocks = 2;
        if (name == "REGION_MERGE")
            backend.adjacent_flips_once = true;
        if (name == "ROUND_ROBIN")
            backend.multiple_flips_once = true;
        if (name == "MANY_CONFLICTS")
            backend.many_flips_once = true;
        if (name == "SMALL_BACKEND")
            backend.sector_cap = 12;
        if (name == "STACK_CAP")
            policy.maximum_memory = {250000};
        if (name == "FAST")
            evaluation.state = CacheState::Unknown;
        if (name == "CROSS_DRIFT") {
            backend.alternating_offset = true;
            backend.offset = 1;
        }
        if (name == "REGION_RESET") {
            backend.fault = Fault::Medium;
            backend.fail_above_sectors = 12;
            backend.elapsed_per_read = 2000;
        }
        if (name == "CANDIDATE_CAP") {
            policy.maximum_candidates = 1;
            backend.fault = Fault::FlipOnce;
            backend.flip_byte = 6 * bytes_per_sector + 8;
        }
        if (name == "EXTENDED") {
            backend.sector_cap = 32;
            backend.alternating_offset = true;
            backend.offset = 1176;
        }
        if (name == "UNKNOWN") {
            evaluation.state = CacheState::Unknown;
            policy.publication_policy = PublicationPolicy::RequireQualifiedCache;
        }
        if (name == "CANCEL")
            cancellation.cancel();
        if (name == "MEMORY")
            policy.maximum_memory = {2352};
        if (name == "FAST_SHORT")
            backend.fault = Fault::Short;
        if (name == "SHORT")
            backend.fault = Fault::Short;
        if (name == "REMOVED")
            backend.fault = Fault::Removal;
        if (name == "FIXED_WRONG")
            backend.fault = Fault::FixedOffset;
        if (name == "RECOVERY")
            backend.fault = Fault::FlipOnce;
        if (name == "RECOVERY")
            backend.flip_byte = 6 * bytes_per_sector + 8;
        if (name == "LOCAL_RECOVERY") {
            backend.fault = Fault::Medium;
            backend.fail_above_sectors = 12;
        }
        if (name == "TARGET_CAP") {
            policy.maximum_reads_per_sector = 2;
            backend.fault = Fault::Medium;
            backend.fail_above_sectors = 12;
        }
        if (name == "DEADLINE")
            backend.fault = Fault::Deadline;
        if (name == "NO_AUDIO")
            backend.fault = Fault::NoAudio;
        if (name == "NO_MEDIA")
            backend.fault = Fault::NoMedia;
        if (name == "PROTOCOL")
            backend.fault = Fault::Protocol;
        if (name == "DROP")
            backend.fault = Fault::DropFrame;
        if (name == "REPEAT")
            backend.fault = Fault::RepeatFrame;
        if (name == "SILENCE")
            backend.wave = Wave::Silence;
        if (name == "PERIODIC")
            backend.wave = Wave::Periodic;
        if (name == "CACHED") {
            policy.publication_policy = PublicationPolicy::RequireQualifiedCache;
            evaluation.state = CacheState::Unknown;
            backend.fault = Fault::CacheHiding;
        }
        ExtractionSession session(identity, audio, policy, evaluation, clock, cancellation);
        const auto result =
            session.extract(backend, track, sink, name == "FAST" || name == "FAST_SHORT");
        if (name == "FAST_SHORT") {
            if (result.quality == Quality::ReadOnly || !sink.bytes.empty())
                throw std::runtime_error("incomplete fast PCM published");
        } else if (name == "WINDOW_UNRESOLVED") {
            std::cout << "window_fault quality=" << static_cast<int>(result.quality)
                      << " published=" << sink.bytes.size() << " calls=" << backend.calls << '\n';
            if (result.quality == Quality::LocallyConsistent || !sink.bytes.empty())
                throw std::runtime_error("unresolved internal window published an earlier block");
        } else if (name == "WINDOW_TERMINAL" || name == "WINDOW_CANCEL" ||
                   name == "WINDOW_DEADLINE") {
            const auto expected = name == "WINDOW_TERMINAL" ? ReadError::Removed
                                  : name == "WINDOW_CANCEL" ? ReadError::Cancelled
                                                            : ReadError::Deadline;
            if (result.termination != expected || !sink.bytes.empty() || backend.calls != 2)
                throw std::runtime_error("prefilled window not discarded on terminal status");
        } else if (name == "FAST") {
            if (result.quality != Quality::ReadOnly || sink.bytes != generate_pcm(track, 17))
                throw std::runtime_error("explicit fast mode contract");
        } else if (name == "CANDIDATE_CAP") {
            if (result.quality != Quality::Uncertain || !sink.bytes.empty())
                throw std::runtime_error("configured candidate overflow accepted");
        } else if (name == "TARGET_CAP") {
            if (result.quality == Quality::LocallyConsistent || !sink.bytes.empty())
                throw std::runtime_error("parent target attempt omitted from cap");
        } else if (name == "DEADLINE") {
            if (result.termination != ReadError::Deadline || !sink.bytes.empty())
                throw std::runtime_error("late PCM published");
        } else if (name == "DROP" || name == "REPEAT") {
            if (result.quality != Quality::LocallyConsistent ||
                sink.bytes == generate_pcm(track, 17))
                throw std::runtime_error("stable corruption limitation not demonstrated");
        } else if (name == "SILENCE") {
            if (result.quality != Quality::LocallyConsistent || !result.alignment_ambiguous ||
                sink.bytes != generate_pcm(track, 17, Wave::Silence))
                throw std::runtime_error("content-equivalent silence mishandled");
        } else if (name == "PERIODIC") {
            if (result.quality != Quality::Uncertain || !sink.bytes.empty())
                throw std::runtime_error("periodic layout mismatch published");
        } else if (name == "UNKNOWN" || name == "CACHED") {
            if (result.quality != Quality::Uncertain || !sink.bytes.empty())
                throw std::runtime_error("unknown cache published");
        } else if (name == "CANCEL") {
            if (result.quality != Quality::Cancelled || backend.calls != 0)
                throw std::runtime_error("cancel dispatched");
        } else if (name == "MEMORY" || name == "STACK_CAP") {
            if (result.quality != Quality::Uncertain ||
                result.termination != ReadError::MemoryLimit)
                throw std::runtime_error("memory cap ignored");
        } else if (name == "SHORT" || name == "REMOVED" || name == "NO_AUDIO" ||
                   name == "NO_MEDIA" || name == "PROTOCOL") {
            if (result.quality != Quality::Unrecoverable || !sink.bytes.empty())
                throw std::runtime_error("terminal/incomplete read published");
        } else if (name == "FIXED_WRONG") {
            if (result.quality != Quality::LocallyConsistent ||
                sink.bytes == generate_pcm(track, 17))
                throw std::runtime_error("fixed-offset limitation hidden");
        } else {
            if (result.quality != Quality::LocallyConsistent ||
                sink.bytes != generate_pcm(track, 17))
                throw std::runtime_error("secure output differs from independent truth");
        }
        if (name == "WINDOW_EIGHT") {
            for (std::size_t i = 0; i < 8; ++i)
                if (backend.requests[i].pass != 0 || backend.requests[i + 8].pass != 1)
                    throw std::runtime_error("eight-block A/B order absent");
            if (backend.requests[16].pass != 0 || backend.requests[16].range.begin.value != 144)
                throw std::runtime_error("window expanded beyond eight retained blocks");
        }
        if (name == "WINDOW_TWO") {
            if (backend.requests.size() < 4 || backend.requests[0].pass != 0 ||
                backend.requests[1].pass != 0 || backend.requests[1].range.begin.value != 32 ||
                backend.requests[2].pass != 1 || backend.requests[3].pass != 1)
                throw std::runtime_error("configured two-block A/A/B/B order absent");
        }
        if (name == "WINDOW_MINIMUM_TWO" &&
            (backend.requests[0].pass != 0 || backend.requests[1].pass != 0 ||
             backend.requests[2].pass != 1))
            throw std::runtime_error("minimum two-block window pass ordering");
        if (name == "REGION_MERGE") {
            bool merged = false;
            for (const auto &request : backend.requests)
                if (request.pass >= 2 && request.range.begin.value == 17 &&
                    request.range.end.value == 29)
                    merged = true;
            if (!merged)
                throw std::runtime_error("overlap-derived neighboring recovery regions not merged");
        }
        if (name == "RECOVERY") {
            bool localized = false;
            for (const auto &request : backend.requests) {
                if (request.pass >= 2 && request.range.end.value - request.range.begin.value <= 12)
                    localized = true;
            }
            if (!localized)
                throw std::runtime_error("conflicting sector reread was not local");
        }
        if (name == "EXTENDED") {
            bool enlarged = false;
            for (const auto &request : backend.requests) {
                enlarged = enlarged || request.range.end.value - request.range.begin.value == 32;
            }
            if (!enlarged)
                throw std::runtime_error("eight-sector context never reread");
        }
        if (name == "LOCAL_RECOVERY" && backend.calls > 20)
            throw std::runtime_error("failed parent observations not included in sector cap");
        if (result.suspects.capacity() != 1)
            throw std::runtime_error("diagnostics not fixed-capacity allocation-free");
        if (session.memory_used().value != 0)
            throw std::runtime_error("retained native memory charge");
        std::cout << "PASS " << name << " reads=" << result.reads
                  << " recoveries=" << result.recoveries << '\n';
        return 0;
    } catch (const std::exception &error) {
        std::cerr << "FAIL " << error.what() << '\n';
        return 1;
    }
}
