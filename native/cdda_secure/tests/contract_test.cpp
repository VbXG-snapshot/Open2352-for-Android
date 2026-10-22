// SPDX-License-Identifier: Apache-2.0
#include "simulated_backend.hpp"
#include <algorithm>
#include <iostream>
#include <limits>
#include <stdexcept>

using namespace open2352;
using namespace test_support;
static void require(bool condition, const char *message) {
    if (!condition) {
        throw std::runtime_error(message);
    }
}
const DeviceIdentity identity{1, 2, 3, 4};
const AudioRange track{{10}, {50}};
const AudioRange block{{12}, {14}};

static void release_owned(ReadResponse &response, SharedBudget &budget) {
    const auto charge = response.memory_charge;
    const auto before = budget.memory_used().value;
    require(charge.value != 0 && before >= charge.value, "owned response exact live charge");
    std::vector<std::uint8_t>().swap(response.pcm);
    require(response.pcm.capacity() == 0 && budget.memory_used().value == before,
            "destroy owned storage before release");
    budget.release(charge);
    response.memory_charge = {0};
    require(budget.memory_used().value == before - charge.value, "release exact owned charge");
}
static void test_case(const std::string &name) {
    ExtractionPolicy policy;
    VirtualClock clock;
    Cancellation cancel;
    SimulatedBackend backend(clock);
    SharedBudget budget(policy, clock);
    ReadSession session(identity, track, budget, cancel);
    if (name == "RANGE") {
        require(pcm_bytes(block)->value == 4704, "range byte count");
        require(!pcm_bytes(AudioRange{{-1}, {1}}), "negative LBA rejected");
        require(!pcm_bytes(AudioRange{{3}, {2}}), "reversed range rejected");
        require(!pcm_bytes(AudioRange{{1}, {1}}), "empty read rejected");
        require(!pcm_bytes(AudioRange{{0}, {std::numeric_limits<std::int64_t>::max()}}),
                "range overflow rejected");
        require(!pcm_bytes(StereoFrameCount{std::numeric_limits<std::uint64_t>::max()}),
                "frame overflow rejected");
        require(pcm_bytes(StereoFrameCount{588})->value == 2352, "frame unit conversion");
    } else if (name == "POLICY") {
        require(policy.validate() == ReadError::None, "finite defaults valid");
        for (int field = 0; field < 10; ++field) {
            auto invalid = policy;
            switch (field) {
            case 0:
                invalid.maximum_reads = 0;
                break;
            case 1:
                invalid.maximum_local_recoveries = 0;
                break;
            case 2:
                invalid.maximum_reads_per_sector = 9;
                break;
            case 3:
                invalid.total_time_ms = 3600001;
                break;
            case 4:
                invalid.local_recovery_time_ms = 0;
                break;
            case 5:
                invalid.maximum_memory.value = 32ULL * 1024 * 1024 + 1;
                break;
            case 6:
                invalid.alignment_window.value = 1177;
                break;
            case 7:
                invalid.cancellation_check_frames = 4097;
                break;
            case 8:
                invalid.maximum_candidates = 5;
                break;
            case 9:
                invalid.maximum_window_blocks = 9;
                break;
            }
            require(invalid.validate() == ReadError::InvalidPolicy, "invalid policy rejected");
        }
        for (const auto blocks : {0U, 1U}) {
            auto invalid = policy;
            invalid.maximum_window_blocks = blocks;
            require(invalid.validate() == ReadError::InvalidPolicy,
                    "complete tail requires at least two total blocks");
        }
        for (const auto blocks : {2U, 8U}) {
            auto valid = policy;
            valid.maximum_window_blocks = blocks;
            require(valid.validate() == ReadError::None, "window endpoints accepted");
        }
    } else if (name == "BUDGET") {
        policy.maximum_reads = 2;
        policy.maximum_local_recoveries = 1;
        SharedBudget small(policy, clock);
        ReadSession one(identity, track, small, cancel);
        ReadSession two(identity, track, small, cancel);
        auto first = one.read_once(backend, block);
        require(first.error == ReadError::None, "first read");
        release_owned(first, small);
        auto second = two.read_once(backend, block);
        require(second.error == ReadError::None, "shared second read");
        require(second.observation.sequence == 2, "sequence belongs to shared operation budget");
        release_owned(second, small);
        require(one.read_once(backend, block).error == ReadError::ReadLimit && backend.calls == 2,
                "no hidden extra reads");
        require(small.consume_recovery(cancel) == ReadError::None, "recovery charged");
        require(small.consume_recovery(cancel) == ReadError::RecoveryLimit,
                "shared recovery exhausted");
    } else if (name == "MEMORY") {
        require(budget.reserve(policy.maximum_memory), "memory cap reservation");
        require(!budget.reserve({1}), "cap plus one rejected");
        require(session.read_once(backend, block).error == ReadError::MemoryLimit &&
                    backend.calls == 0,
                "backend allocation prevented");
        budget.release(policy.maximum_memory);
        require(!budget.reserve({std::numeric_limits<std::uint64_t>::max()}),
                "memory overflow rejected");
        auto response = session.read_once(backend, block);
        require(response.pcm.size() == 4704 && budget.memory_used().value == 4704,
                "returned buffer remains charged");
        release_owned(response, budget);
        require(budget.memory_used().value == 0, "caller releases owned buffer");
    } else if (name == "PCM") {
        std::uint8_t unaligned[5]{};
        encode_stereo_frame(unaligned + 1, -32768, 0x1234);
        require(unaligned[1] == 0 && unaligned[2] == 0x80 && unaligned[3] == 0x34 &&
                    unaligned[4] == 0x12,
                "little endian unaligned stereo");
    } else if (name == "SINGLE_READ") {
        auto response = session.read_once(backend, block, 2, 7);
        require(response.error == ReadError::None && backend.calls == 1, "one backend command");
        require(response.pcm == generate_pcm(block, 17), "full source PCM preserved");
        require(response.observation.sequence == 1 && response.observation.pass == 2 &&
                    response.observation.cache_epoch == 7,
                "observation retained");
        release_owned(response, budget);
        require(budget.memory_used().value == 0, "single read owned response released");
    } else if (name == "BOUNDARY") {
        auto invalid = session.read_once(backend, {{9}, {12}});
        require(invalid.error == ReadError::InvalidRange, "no lead-in or data context");
        require(invalid.observation.requested_range.begin.value == 9 &&
                    invalid.observation.identity == identity,
                "rejected request still traceable");
        require(session.read_once(backend, {{49}, {51}}).error == ReadError::InvalidRange,
                "no lead-out context");
        require(session.read_once(backend, {{10}, {35}}).error == ReadError::InvalidRange,
                "backend sector cap");
        require(backend.calls == 0, "invalid ranges never sent");
        auto first = session.read_once(backend, {{10}, {11}});
        require(first.error == ReadError::None, "first sector legal");
        release_owned(first, budget);
        auto last = session.read_once(backend, {{49}, {50}});
        require(last.error == ReadError::None, "last sector legal");
        release_owned(last, budget);
        require(budget.memory_used().value == 0, "boundary owned responses released");
    } else if (name == "IDENTITY") {
        backend.stale = true;
        require(session.read_once(backend, block).error == ReadError::StaleIdentity,
                "stale response rejected");
        backend.stale = false;
        require(session.read_once(backend, block).error == ReadError::StaleIdentity &&
                    backend.calls == 1,
                "identity invalidation sticky");
        require(budget.memory_used().value == 0, "stale PCM discarded");
    } else if (name == "CANCEL") {
        cancel.cancel();
        require(session.read_once(backend, block).error == ReadError::Cancelled &&
                    backend.calls == 0,
                "cancel before IO");
        Cancellation later;
        SharedBudget later_budget(policy, clock);
        ReadSession later_session(identity, track, later_budget, later);
        backend.fault = Fault::Cancel;
        backend.cancel_signal = &later;
        auto response = later_session.read_once(backend, block);
        require(response.error == ReadError::Cancelled && response.pcm.empty(),
                "late cancellation discards result");
        require(later_budget.memory_used().value == 0, "cancel frees response charge");
    } else if (name == "DEADLINE") {
        clock.time = 3600000;
        require(session.read_once(backend, block).error == ReadError::Deadline &&
                    backend.calls == 0,
                "deadline does not reset");
        clock.time = 0;
        backend.fault = Fault::Deadline;
        auto response = session.read_once(backend, block);
        require(response.error == ReadError::Deadline && response.pcm.empty(),
                "late result discarded");
        clock.time = std::numeric_limits<std::int64_t>::max() - 1;
        SharedBudget overflow(policy, clock);
        require(overflow.status(cancel) == ReadError::InvalidPolicy, "deadline overflow rejected");
    } else if (name == "ERRORS") {
        const Fault faults[]{Fault::Timeout, Fault::Transport,     Fault::Protocol,
                             Fault::Medium,  Fault::UnitAttention, Fault::NoAudio,
                             Fault::NoMedia, Fault::Removal};
        const ReadError expected[]{ReadError::Timeout,       ReadError::Transport,
                                   ReadError::Protocol,      ReadError::Medium,
                                   ReadError::UnitAttention, ReadError::NoAudio,
                                   ReadError::NoMedia,       ReadError::Removed};
        for (std::size_t i = 0; i < 8; ++i) {
            SharedBudget local(policy, clock);
            ReadSession fresh(identity, track, local, cancel);
            backend.fault = faults[i];
            auto response = fresh.read_once(backend, block);
            require(response.error == expected[i] && response.pcm.empty(),
                    "structured error preserved");
            require(local.reads() == 1 && local.memory_used().value == 0,
                    "failed IO charged once memory freed");
        }
    } else if (name == "SHORT_READ") {
        backend.fault = Fault::Short;
        auto response = session.read_once(backend, block);
        require(response.error == ReadError::ShortRead && response.pcm.empty(),
                "short read not success or padded");
    } else if (name == "EPOCH") {
        EpochLedger ledger(identity);
        CacheEvaluation evaluation{identity};
        require(!ledger.establish(evaluation, true, {4096}) && ledger.epoch() == 0,
                "unknown cache never independent");
        evaluation.state = CacheState::EvaluatedEviction;
        evaluation.method_key = 1;
        evaluation.cache_bound = {64};
        evaluation.prefetch_bound = {16};
        require(!ledger.establish(evaluation, true, {111}), "insufficient eviction rejected");
        require(!ledger.establish(evaluation, false, {112}), "failed eviction rejected");
        require(ledger.establish(evaluation, true, {112}) && ledger.epoch() == 1,
                "qualified bounded model epoch");
        evaluation.identity.bridge_key++;
        require(!ledger.establish(evaluation, true, {112}) && ledger.epoch() == 1,
                "evaluation identity bound");
        evaluation.identity = identity;
        evaluation.cache_bound = {4096};
        require(!ledger.establish(evaluation, true, {8192}), "eviction cap enforced");
    } else if (name == "QUALITY") {
        require(quality_for(ReadError::None, true) == Quality::ReadOnly, "single read not secure");
        require(quality_for(ReadError::Cancelled, true) == Quality::Cancelled,
                "cancellation quality");
        require(quality_for(ReadError::ReadLimit, true) == Quality::Uncertain,
                "candidate budget exhaustion");
        require(quality_for(ReadError::Medium, false) == Quality::Unrecoverable,
                "no candidate media failure");
        require(quality_for(ReadError::Removed, true) == Quality::Unrecoverable,
                "removal terminal");
        ExtractionResult result;
        require(result.external_verification == ExternalVerification::NotPerformed,
                "no external verification fabrication");
    } else if (name == "FAULTS") {
        auto source = generate_pcm(block, 17);
        for (auto fault :
             {Fault::FlipOnce, Fault::PersistentFlip, Fault::CacheHiding, Fault::FixedOffset,
              Fault::RandomOffset, Fault::DropFrame, Fault::RepeatFrame}) {
            SimulatedBackend model(clock);
            model.fault = fault;
            ReadRequest request{block, identity, {3600000}, {4704}, 1, 0, 0};
            auto first = model.read_once(request, cancel);
            auto second = model.read_once(request, cancel);
            require(first.pcm != source && first.pcm.size() == source.size(),
                    "fault actually changes complete PCM");
            if (fault == Fault::FlipOnce) {
                require(second.pcm == source, "transient fault recovers");
            }
            if (fault == Fault::PersistentFlip || fault == Fault::CacheHiding) {
                require(first.pcm == second.pcm, "identical corruption defeats repeat comparison");
            }
        }
        require(generate_pcm(block, 17, Wave::Silence) == std::vector<std::uint8_t>(4704, 0),
                "silence ambiguity fixture");
        auto periodic = generate_pcm(block, 17, Wave::Periodic);
        require(std::equal(periodic.begin(), periodic.begin() + 32, periodic.begin() + 32),
                "periodic ambiguity fixture");
        auto overlap = generate_pcm({{13}, {15}}, 17);
        require(std::equal(source.begin() + 2352, source.end(), overlap.begin()),
                "overlap truth independent of request layout");
        for (auto shift : {-1176, -588, -587, -1, 1, 587, 588, 1176}) {
            auto shifted = generate_pcm(block, 17, Wave::Deterministic, shift);
            require(shifted != source && shifted.size() == source.size(),
                    "whole frame jitter fixtures");
        }
    } else if (name == "REPRODUCIBILITY") {
        SimulatedBackend left(clock);
        SimulatedBackend right(clock);
        left.fault = right.fault = Fault::RandomOffset;
        ReadRequest request{block, identity, {3600000}, {4704}, 1, 0, 0};
        for (int i = 0; i < 20; ++i) {
            require(left.read_once(request, cancel).pcm == right.read_once(request, cancel).pcm,
                    "same seed reproduces faults");
        }
        require(generate_pcm(block, 17) != generate_pcm(block, 18), "seed changes truth");
    } else {
        throw std::runtime_error("unknown test case");
    }
}
int main(int argc, char **argv) {
    try {
        require(argc == 2, "one named contract case required");
        test_case(argv[1]);
        std::cout << "PASS " << argv[1] << '\n';
        return 0;
    } catch (const std::exception &error) {
        std::cerr << "FAIL " << (argc > 1 ? argv[1] : "arguments") << ": " << error.what() << '\n';
        return 1;
    }
}
