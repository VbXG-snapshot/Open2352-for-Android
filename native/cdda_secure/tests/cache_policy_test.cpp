// SPDX-License-Identifier: Apache-2.0
#include "open2352/cache_policy.hpp"
#include "simulated_backend.hpp"
#include <iostream>
#include <stdexcept>
using namespace open2352;
using namespace test_support;
struct CapacityBackend final : ReadBackend {
    std::uint32_t capacity{0}, prefetch{0};
    std::vector<ReadRequest> requests;
    std::vector<bool> resident;
    std::vector<std::int64_t> fifo;
    Cancellation *cancel_signal{nullptr};
    std::size_t fail_at{0};
    ReadError injected{ReadError::None};
    bool stable_wrong{false};
    CapacityBackend(std::uint32_t b, std::uint32_t p)
        : capacity(b), prefetch(p), resident(600, false) {}
    SectorCount maximum_sectors() const noexcept override {
        return {32};
    }
    void touch(std::int64_t sector) {
        if (sector < 0 || sector >= 600 || capacity == 0 ||
            resident[static_cast<std::size_t>(sector)])
            return;
        if (fifo.size() == capacity) {
            resident[static_cast<std::size_t>(fifo.front())] = false;
            fifo.erase(fifo.begin());
        }
        fifo.push_back(sector);
        resident[static_cast<std::size_t>(sector)] = true;
    }
    ReadResponse read_once(const ReadRequest &request, const Cancellation &) override {
        requests.push_back(request);
        const bool cached = resident[300];
        ReadResponse response;
        response.observation = {request.range, request.identity,    request.sequence,
                                request.pass,  request.cache_epoch, 1};
        response.pcm = generate_pcm(request.range, 17);
        if (fail_at == requests.size()) {
            if (cancel_signal)
                cancel_signal->cancel();
            response.error = injected;
            if (injected == ReadError::ShortRead)
                response.pcm.pop_back();
            return response;
        }
        if ((cached || stable_wrong) && request.range.begin.value <= 300 &&
            request.range.end.value > 300)
            response
                .pcm[static_cast<std::size_t>(300 - request.range.begin.value) * bytes_per_sector +
                     8] ^= 0x40;
        for (auto sector = request.range.begin.value; sector < request.range.end.value + prefetch;
             ++sector)
            touch(sector);
        return response;
    }
};
int main() {
    try {
        {
            VirtualClock time;
            Cancellation stop;
            SharedBudget ledger({}, time);
            const DeviceIdentity device{1, 2, 3, 4};
            ReadSession session(device, {{0}, {1000}}, ledger, stop);
            CacheReader cache(device, {{0}, {1000}}, session, ledger, stop, time);
            struct Limited final : ReadBackend {
                SimulatedBackend source;
                bool fail_second{false};
                unsigned calls{0};
                std::uint32_t cap{32};
                explicit Limited(VirtualClock &clock) : source(clock) {
                    source.sector_cap = 32;
                }
                SectorCount maximum_sectors() const noexcept override {
                    return {cap};
                }
                ReadResponse read_once(const ReadRequest &request,
                                       const Cancellation &cancel) override {
                    ++calls;
                    if (request.range.end.value - request.range.begin.value > 16 ||
                        (fail_second && calls == 2)) {
                        ReadResponse response;
                        response.error = ReadError::Protocol;
                        response.observation = {request.range,       request.identity,
                                                request.sequence,    request.pass,
                                                request.cache_epoch, 0};
                        return response;
                    }
                    return source.read_once(request, cancel);
                }
            } backend(time);
            ExtractionResult result;
            if (cache.heuristic_remote(backend, {{0}, {128}}, 1, {9000}, result) !=
                    ReadError::None ||
                backend.calls != 2 || result.heuristic_commands != 2 ||
                result.heuristic_sectors != 32 || ledger.reads() != 2)
                throw std::runtime_error("remote 32-sector workset must use two safe commands");
            if (backend.source.requests[0].range.begin.value != 160 ||
                backend.source.requests[1].range.begin.value != 176)
                throw std::runtime_error("remote split changed legal workset positions");
            for (const auto &request : backend.source.requests)
                if (request.deadline.milliseconds != 9000 || request.cache_epoch != 0)
                    throw std::runtime_error("split reset deadline or fabricated epoch");
            for (const auto cap : {16U, 7U}) {
                backend.cap = cap;
                backend.calls = 0;
                const auto before = ledger.reads();
                ExtractionResult capped;
                const auto commands = (32U + cap - 1) / cap;
                if (cache.heuristic_remote(backend, {{0}, {128}}, 1, {9000}, capped) !=
                        ReadError::None ||
                    backend.calls != commands || capped.heuristic_commands != commands ||
                    capped.heuristic_sectors != 32 || ledger.reads() - before != commands)
                    throw std::runtime_error(
                        "backend cap truncated remote workset or command accounting");
            }
            backend.cap = 32;
            backend.calls = 0;
            backend.fail_second = true;
            ExtractionResult failure;
            if (cache.heuristic_remote(backend, {{0}, {128}}, 1, {9000}, failure) !=
                    ReadError::Protocol ||
                backend.calls != 2 || failure.heuristic_commands != 2 ||
                failure.heuristic_sectors != 16)
                throw std::runtime_error("second remote command fatal failure was hidden");
        }
        VirtualClock clock;
        Cancellation cancellation;
        ExtractionPolicy policy;
        SharedBudget budget(policy, clock);
        const DeviceIdentity identity{1, 2, 3, 4};
        const AudioRange audio{{0}, {200}};
        ReadSession session(identity, audio, budget, cancellation);
        SimulatedBackend backend(clock);
        CacheReader reader(identity, audio, session, budget, cancellation, clock);
        CacheEvaluation evaluation{identity};
        auto unknown = reader.read(backend, {{80}, {104}}, evaluation, 1);
        if (unknown.epoch != 0 || unknown.evidence != IndependenceEvidence::Unknown) {
            throw std::runtime_error("unknown cache falsely qualified");
        }
        destroy_pcm(unknown.response, budget);
        evaluation.state = CacheState::EvaluatedEviction;
        evaluation.method_key = 1;
        evaluation.cache_bound = {32};
        evaluation.prefetch_bound = {4};
        const auto before = budget.reads();
        auto observed = reader.read(backend, {{80}, {104}}, evaluation, 2);
        if (observed.response.error != ReadError::None || observed.epoch != 1 ||
            observed.evicted_sectors != 68 || budget.reads() - before != 4) {
            throw std::runtime_error("epoch requires 68 actual distinct legal sectors plus target");
        }
        destroy_pcm(observed.response, budget);
        for (std::size_t index = 1; index < 4; ++index) {
            const auto &range = backend.requests[index].range;
            if (range.end.value > 76 && range.begin.value < 108)
                throw std::runtime_error("eviction entered guard/prefetch");
            for (std::size_t earlier = 1; earlier < index; ++earlier) {
                const auto &other = backend.requests[earlier].range;
                if (range.begin.value < other.end.value && other.begin.value < range.end.value)
                    throw std::runtime_error("eviction reread counted twice");
            }
        }
        evaluation.cache_bound = {4096};
        const auto capped_calls = backend.calls;
        auto capped = reader.read(backend, {{80}, {104}}, evaluation, 2);
        if (capped.epoch != 0 || backend.calls != capped_calls + 1)
            throw std::runtime_error("over-cap model manufactured eviction");
        destroy_pcm(capped.response, budget);
        evaluation.cache_bound = {32};
        backend.elapsed_per_read = 4000;
        auto slow = reader.read(backend, {{80}, {104}}, evaluation, 2);
        if (slow.epoch != 0 || slow.response.error != ReadError::Deadline)
            throw std::runtime_error("ten-second eviction deadline ignored");
        backend.elapsed_per_read = 0;
        clock.time = 0;
        evaluation.identity.bridge_key++;
        auto mismatch = reader.read(backend, {{80}, {104}}, evaluation, 3);
        if (mismatch.epoch != 0) {
            throw std::runtime_error("wrong bridge evaluation reused");
        }
        destroy_pcm(mismatch.response, budget);
        evaluation.identity = identity;
        backend.fault = Fault::Short;
        auto failed = reader.read(backend, {{80}, {104}}, evaluation, 4);
        if (failed.epoch != 0 || failed.response.error != ReadError::ShortRead ||
            budget.memory_used().value != 0) {
            throw std::runtime_error("failed eviction cannot establish epoch");
        }
        backend.fault = Fault::Deadline;
        evaluation.state = CacheState::EvaluatedNonCaching;
        auto late = reader.read(backend, {{80}, {104}}, evaluation, 5, MonotonicDeadline{30});
        if (late.response.error != ReadError::Deadline || late.epoch != 0 || clock.time != 30) {
            throw std::runtime_error("local deadline did not tighten target command");
        }
        for (const auto capacity : {1U, 16U, 64U, 128U}) {
            for (const auto prefetch : {0U, 1U, 8U, 16U}) {
                VirtualClock modeled_clock;
                SharedBudget modeled_budget(policy, modeled_clock);
                const AudioRange modeled_audio{{0}, {600}};
                ReadSession modeled_session(identity, modeled_audio, modeled_budget, cancellation);
                CacheReader modeled_reader(identity, modeled_audio, modeled_session, modeled_budget,
                                           cancellation, modeled_clock);
                CapacityBackend modeled_backend(capacity, prefetch);
                modeled_backend.touch(300);
                CacheEvaluation model{identity, CacheState::EvaluatedEviction, 1};
                model.cache_bound = {capacity};
                model.prefetch_bound = {prefetch};
                auto observation = modeled_reader.read(modeled_backend, {{296}, {320}}, model, 1);
                if (observation.epoch != 1 ||
                    observation.evicted_sectors != capacity + prefetch + 32 ||
                    observation.response.pcm != generate_pcm({{296}, {320}}, 17))
                    throw std::runtime_error("FIFO capacity/prefetch eviction model failed");
                destroy_pcm(observation.response, modeled_budget);
                if (modeled_budget.reads() != modeled_backend.requests.size() ||
                    modeled_budget.memory_used().value != 0)
                    throw std::runtime_error("modeled eviction accounting mismatch");
            }
        }
        // Exhaustive finite matrix over declared test domains; not all hardware models.
        std::size_t combinations = 0;
        for (const auto actual_b : {63U, 64U, 65U, 512U})
            for (const auto actual_p : {0U, 7U, 8U, 9U})
                for (const auto space : {112LL, 113LL, 114LL, 600LL})
                    for (const auto interruption : {ReadError::None, ReadError::ShortRead,
                                                    ReadError::Medium, ReadError::Cancelled}) {
                        VirtualClock time;
                        Cancellation stop;
                        SharedBudget ledger(policy, time);
                        AudioRange extent{{0}, {space}};
                        ReadSession reads(identity, extent, ledger, stop);
                        CacheReader cache(identity, extent, reads, ledger, stop, time);
                        CapacityBackend drive(actual_b, actual_p);
                        drive.fail_at = interruption == ReadError::None ? 0 : 2;
                        drive.injected =
                            interruption == ReadError::Cancelled ? ReadError::None : interruption;
                        if (interruption == ReadError::Cancelled)
                            drive.cancel_signal = &stop;
                        CacheEvaluation model{identity, CacheState::EvaluatedEviction, 1};
                        model.cache_bound = {64};
                        model.prefetch_bound = {8};
                        // target 0..1 excludes 0..9; legal space threshold is 104 sectors.
                        DiagnosticLog log;
                        auto read = cache.read(drive, {{0}, {1}}, model, 3, std::nullopt, &log);
                        const bool enough = space >= 113; // B+P+32 =104, plus excluded9.
                        const bool interrupted = enough && interruption != ReadError::None;
                        if ((read.epoch != 0) != (enough && !interrupted))
                            throw std::runtime_error(
                                "legal-space/interruption matrix epoch violation");
                        if (interrupted && drive.requests.size() != 2)
                            throw std::runtime_error("target I/O followed failed eviction");
                        std::size_t events = 0;
                        for (const auto &event : log) {
                            if (event.action != DiagnosticAction::Evict ||
                                event.observation.sequence != drive.requests[events].sequence ||
                                event.observation.cache_epoch != 0)
                                throw std::runtime_error("eviction provenance fabricated");
                            ++events;
                        }
                        if (events != (enough ? drive.requests.size() - (interrupted ? 0 : 1) : 0))
                            throw std::runtime_error("eviction provenance incomplete");
                        destroy_pcm(read.response, ledger);
                        if (ledger.memory_used().value != 0)
                            throw std::runtime_error("eviction interruption leaked charge");
                        ++combinations;
                    }
        for (int key = 0; key < 6; ++key) {
            VirtualClock time;
            Cancellation stop;
            SharedBudget ledger(policy, time);
            AudioRange extent{{0}, {600}};
            ReadSession reads(identity, extent, ledger, stop);
            CacheReader cache(identity, extent, reads, ledger, stop, time);
            CapacityBackend drive(64, 8);
            CacheEvaluation model{identity, CacheState::EvaluatedEviction, 1};
            model.cache_bound = {64};
            model.prefetch_bound = {8};
            if (key == 0)
                ++model.identity.device_key;
            if (key == 1)
                ++model.identity.firmware_key;
            if (key == 2)
                ++model.identity.bridge_key;
            if (key == 3)
                ++model.identity.media_generation;
            if (key == 4)
                model.method_key = 0;
            if (key == 5)
                model.state = CacheState::Unknown;
            auto read = cache.read(drive, {{296}, {320}}, model, 1);
            if (read.epoch != 0 || read.evidence != IndependenceEvidence::Unknown ||
                drive.requests.size() != 1)
                throw std::runtime_error("mismatched identity/unknown model promoted or evicted");
            destroy_pcm(read.response, ledger);
        }
        for (const bool wrong_model : {false, true}) {
            VirtualClock time;
            Cancellation stop;
            SharedBudget ledger(policy, time);
            AudioRange extent{{0}, {600}};
            ReadSession reads(identity, extent, ledger, stop);
            CacheReader cache(identity, extent, reads, ledger, stop, time);
            CapacityBackend drive(wrong_model ? 512 : 64, 8);
            drive.touch(300);
            drive.stable_wrong = !wrong_model;
            CacheEvaluation model{identity, CacheState::EvaluatedEviction, 1};
            model.cache_bound = {64};
            model.prefetch_bound = {8};
            auto read = cache.read(drive, {{296}, {320}}, model, 1);
            if (read.epoch != 1 || read.response.pcm == generate_pcm({{296}, {320}}, 17))
                throw std::runtime_error("stable wrong/wrong model limitation concealed");
            destroy_pcm(read.response, ledger);
        }
        std::cout << "PASS cache actual I/O plus 16 FIFO and " << combinations
                  << " boundary/interruption combinations\n";
        return 0;
    } catch (const std::exception &error) {
        std::cerr << "FAIL " << error.what() << '\n';
        return 1;
    }
}
