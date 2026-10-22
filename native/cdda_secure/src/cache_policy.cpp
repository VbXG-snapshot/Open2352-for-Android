// SPDX-License-Identifier: Apache-2.0
#include "open2352/cache_policy.hpp"
#include <algorithm>
#include <limits>
namespace open2352 {
void destroy_pcm(ReadResponse &response, SharedBudget &budget) noexcept {
    std::vector<std::uint8_t>().swap(response.pcm);
    budget.release(response.memory_charge);
    response.memory_charge = {0};
}
CacheReader::CacheReader(DeviceIdentity identity, AudioRange audio, ReadSession &session,
                         SharedBudget &budget, const Cancellation &cancellation,
                         const MonotonicClock &clock)
    : identity_(identity), audio_(audio), session_(session), budget_(budget),
      cancellation_(cancellation), clock_(clock) {}
CacheRead CacheReader::read(ReadBackend &backend, AudioRange target,
                            const CacheEvaluation &evaluation, std::uint32_t pass,
                            std::optional<MonotonicDeadline> command_deadline,
                            DiagnosticLog *diagnostics) {
    CacheRead result;
    if (!contains(audio_, target)) {
        result.response.error = ReadError::InvalidRange;
        return result;
    }
    bool qualified = evaluation.identity == identity_ && evaluation.method_key != 0;
    auto evidence = IndependenceEvidence::Unknown;
    if (qualified && evaluation.state == CacheState::EvaluatedNonCaching) {
        evidence = IndependenceEvidence::EvaluatedNonCaching;
    } else if (qualified && evaluation.state == CacheState::EvaluatedEviction) {
        const auto required = static_cast<std::uint64_t>(evaluation.cache_bound.value) +
                              evaluation.prefetch_bound.value + 32;
        const auto prefetch = static_cast<std::int64_t>(evaluation.prefetch_bound.value);
        qualified = evaluation.cache_bound.value != 0 && required <= 4096;
        const auto excluded_begin = std::max(audio_.begin.value, target.begin.value - prefetch);
        const auto excluded_end = target.end.value > audio_.end.value - prefetch
                                      ? audio_.end.value
                                      : target.end.value + prefetch;
        const auto available = static_cast<std::uint64_t>(excluded_begin - audio_.begin.value) +
                               static_cast<std::uint64_t>(audio_.end.value - excluded_end);
        qualified = qualified && available >= required && backend.maximum_sectors().value != 0;
        if (qualified) {
            const auto interval = std::min<std::uint64_t>(10000, budget_.remaining_ms());
            MonotonicDeadline deadline{clock_.now_ms() + static_cast<std::int64_t>(interval)};
            if (command_deadline && command_deadline->milliseconds < deadline.milliseconds) {
                deadline = *command_deadline;
            }
            const AudioRange regions[]{{audio_.begin, {excluded_begin}},
                                       {{excluded_end}, audio_.end}};
            for (const auto region : regions) {
                auto position = region.begin.value;
                while (position < region.end.value && result.evicted_sectors < required) {
                    const auto count = std::min<std::uint64_t>(
                        {static_cast<std::uint64_t>(region.end.value - position),
                         backend.maximum_sectors().value, required - result.evicted_sectors});
                    auto eviction = session_.read_once(
                        backend, {{position}, {position + static_cast<std::int64_t>(count)}}, pass,
                        0, deadline);
                    if (diagnostics && eviction.observation.sequence != 0) {
                        ExtractionDiagnostic record;
                        record.action = DiagnosticAction::Evict;
                        record.logical_target = target;
                        record.observation = eviction.observation;
                        record.error = eviction.error;
                        record.backend_error = eviction.backend_error;
                        record.termination_error = eviction.termination_error;
                        record.postcondition_error = eviction.postcondition_error;
                        record.backend_observation = eviction.backend_observation;
                        record.transport = eviction.transport;
                        record.exception = eviction.exception;
                        record.deadline = deadline;
                        diagnostics->append(record);
                    }
                    if (eviction.error != ReadError::None) {
                        result.response = std::move(eviction);
                        return result;
                    }
                    destroy_pcm(eviction, budget_);
                    result.evicted_sectors += static_cast<std::uint32_t>(count);
                    position += static_cast<std::int64_t>(count);
                }
            }
            qualified = result.evicted_sectors == required;
            evidence = IndependenceEvidence::EvaluatedEviction;
        }
    } else {
        qualified = false;
    }
    if (next_epoch_ == std::numeric_limits<std::uint64_t>::max()) {
        qualified = false;
    }
    const auto prospective_epoch = qualified ? next_epoch_ + 1 : 0;
    result.response =
        session_.read_once(backend, target, pass, prospective_epoch, command_deadline);
    if (result.response.error == ReadError::None && qualified) {
        next_epoch_ = prospective_epoch;
        result.epoch = next_epoch_;
        result.evidence = evidence;
    }
    return result;
}
ReadError CacheReader::heuristic_remote(ReadBackend &backend, AudioRange window, std::uint32_t pass,
                                        MonotonicDeadline deadline, ExtractionResult &result) {
    const auto status = budget_.status(cancellation_);
    if (status != ReadError::None)
        return status;
    const AudioRange regions[]{
        {audio_.begin, {std::max(audio_.begin.value, window.begin.value - 32)}},
        {{std::min(audio_.end.value, window.end.value + 32)}, audio_.end}};
    for (const auto region : regions) {
        const auto workset = std::min<std::int64_t>(32, region.end.value - region.begin.value);
        if (workset <= 0 || backend.maximum_sectors().value == 0)
            continue;
        // Same conservative command payload as the real probe. A workset is not
        // a command: retain all 32 sectors, with real dispatch/deadline accounting.
        std::int64_t completed = 0;
        while (completed < workset) {
            const auto count =
                std::min<std::int64_t>({workset - completed, backend.maximum_sectors().value, 16});
            const auto position = region.begin.value + completed;
            auto response =
                session_.read_once(backend, {{position}, {position + count}}, pass, 0, deadline);
            if (response.dispatched)
                ++result.heuristic_commands;
            ExtractionDiagnostic record;
            record.action = DiagnosticAction::HeuristicRemote;
            record.logical_target = window;
            record.observation = response.observation;
            record.error = response.error;
            record.backend_error = response.backend_error;
            record.termination_error = response.termination_error;
            record.postcondition_error = response.postcondition_error;
            record.backend_observation = response.backend_observation;
            record.transport = response.transport;
            record.exception = response.exception;
            record.deadline = deadline;
            result.diagnostics.append(record);
            const auto error = response.error;
            if (error == ReadError::None)
                result.heuristic_sectors += static_cast<std::uint32_t>(count);
            destroy_pcm(response, budget_);
            if (error != ReadError::None)
                return error;
            completed += count;
        }
        return ReadError::None;
    }
    ++result.heuristic_skipped;
    return ReadError::None;
}
} // namespace open2352
