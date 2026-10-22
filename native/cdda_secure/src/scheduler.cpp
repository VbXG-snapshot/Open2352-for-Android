// SPDX-License-Identifier: Apache-2.0
#include "open2352/alignment.hpp"
#include "open2352/consensus.hpp"
#include "open2352/extraction.hpp"
#include <algorithm>
#include <array>
#include <memory>
#include <new>
namespace open2352 {
namespace {
constexpr std::size_t capacity = 144;
ReadError checkpoint(SharedBudget &budget, const Cancellation &cancel, const char *site) noexcept {
#ifdef OPEN2352_SCHEDULER_CHECKPOINT
    OPEN2352_SCHEDULER_CHECKPOINT(site);
#else
    (void)site;
#endif
    return budget.status(cancel);
}
struct DiagnosticScope {
    DiagnosticLog &log;
    ExtractionDiagnostic &record;
    ~DiagnosticScope() {
        if (record.observation.sequence != 0)
            log.append(record);
    }
};
struct Observation {
    ReadResponse response;
    std::int32_t shift{0};
    std::uint64_t epoch{0};
};
struct Region {
    AudioRange range{};
    std::uint32_t chunk{16};
    bool extended{false};
    std::int64_t next{0};
    DiagnosticCause cause{DiagnosticCause::MissingEvidence};
};
class Reservation {
    SharedBudget &budget_;
    ByteCount bytes_;
    bool valid_;

  public:
    Reservation(SharedBudget &budget, ByteCount bytes)
        : budget_(budget), bytes_(bytes), valid_(budget.reserve(bytes)) {}
    ~Reservation() {
        if (valid_)
            budget_.release(bytes_);
    }
    bool valid() const noexcept {
        return valid_;
    }
};
struct Window {
    std::array<SectorConsensus, capacity> sectors;
    std::array<std::uint32_t, capacity> attempts{};
    std::array<std::int64_t, capacity> deadlines{};
    std::array<Observation, capacity * 8> observations;
    std::array<Region, capacity> regions{};
    std::array<std::uint8_t, capacity * bytes_per_sector> output{};
    AudioRange range{};
    bool incoming_seam_present{false};
    bool incoming_seam_qualified{false};
    // Exact selected seam prefix, inline and included in sizeof(Window) charge.
    // Qualification of a committed-left pair never transfers to changed PCM.
    std::array<std::uint8_t, 1024> incoming_selected_prefix{};
    std::size_t count{0}, jobs{0}, cursor{0};
    SharedBudget &budget;
    DiagnosticLog &diagnostics;
    const Cancellation &cancellation;
    explicit Window(SharedBudget &value, DiagnosticLog &log, const Cancellation &cancel)
        : budget(value), diagnostics(log), cancellation(cancel) {
#ifdef OPEN2352_WINDOW_CONSTRUCTION
        OPEN2352_WINDOW_CONSTRUCTION();
#endif
    }
    void record(DiagnosticAction action, AudioRange target, DiagnosticCause cause) {
        ExtractionDiagnostic event;
        event.action = action;
        event.cause = cause;
        event.logical_target = target;
        event.deadline = budget.deadline();
        for (auto lba = target.begin.value; lba < target.end.value; ++lba) {
            if (checkpoint(budget, cancellation, "region-record") != ReadError::None)
                return;
            const auto index = static_cast<std::size_t>(lba - range.begin.value);
            event.deadline.milliseconds = std::min(event.deadline.milliseconds, deadlines[index]);
            event.maximum_target_attempts =
                std::max(event.maximum_target_attempts, attempts[index]);
        }
        diagnostics.append(event);
    }
    ~Window() {
        for (auto &o : observations)
            destroy_pcm(o.response, budget);
    }
    void enqueue(AudioRange range_value, bool extended = false,
                 DiagnosticCause cause = DiagnosticCause::MissingEvidence) {
        range_value.begin.value = std::max(range.begin.value, range_value.begin.value);
        range_value.end.value = std::min(range.end.value, range_value.end.value);
        if (range_value.begin.value >= range_value.end.value)
            return;
        Region merged{range_value, 16, extended, range_value.begin.value, cause};
        for (std::size_t i = 0; i < jobs;) {
            if (checkpoint(budget, cancellation, "region-merge") != ReadError::None)
                return;
            const auto &other = regions[i];
            if (other.range.begin.value < merged.range.end.value &&
                merged.range.begin.value < other.range.end.value) {
                merged.range.begin.value =
                    std::min(merged.range.begin.value, other.range.begin.value);
                merged.range.end.value = std::max(merged.range.end.value, other.range.end.value);
                record(DiagnosticAction::RegionMerge, merged.range, cause);
                merged.chunk = std::min(merged.chunk, other.chunk);
                merged.extended = merged.extended || other.extended;
                regions[i] = regions[--jobs];
                i = 0;
            } else
                ++i;
        }
        merged.next = merged.range.begin.value;
        if (jobs < regions.size()) {
            regions[jobs++] = merged;
            record(DiagnosticAction::RegionCreate, merged.range, cause);
        }
    }
};
AudioRange layout(AudioRange audio, AudioRange payload, std::uint32_t pass, bool extended) {
    const auto left = extended ? 8 : 4 + pass % 2;
    const auto right = extended ? 8 : 4 - pass % 2;
    return {{std::max(audio.begin.value, payload.begin.value - left)},
            {std::min(audio.end.value, payload.end.value + right)}};
}
const std::uint8_t *mapped(const Observation &o, std::int64_t lba, std::int64_t frame,
                           std::size_t bytes) {
    const auto offset =
        (lba - o.response.observation.requested_range.begin.value) * 588 + o.shift + frame;
    if (offset < 0 || static_cast<std::uint64_t>(offset) * 4 > o.response.pcm.size())
        return nullptr;
    const auto byte = static_cast<std::size_t>(offset) * 4;
    if (bytes > o.response.pcm.size() - byte)
        return nullptr;
    return o.response.pcm.data() + byte;
}
} // namespace
ExtractionSession::ExtractionSession(DeviceIdentity identity, AudioRange audio,
                                     ExtractionPolicy policy, CacheEvaluation evaluation,
                                     const MonotonicClock &clock, const Cancellation &cancellation)
    : identity_(identity), audio_(audio), policy_(policy), evaluation_(evaluation), clock_(clock),
      cancellation_(cancellation), owned_budget_(std::make_unique<SharedBudget>(policy, clock)),
      budget_(*owned_budget_), reader_(identity, audio, budget_, cancellation),
      cache_(identity, audio, reader_, budget_, cancellation, clock) {}
ExtractionSession::ExtractionSession(DeviceIdentity identity, AudioRange audio,
                                     ExtractionPolicy policy, CacheEvaluation evaluation,
                                     const MonotonicClock &clock, const Cancellation &cancellation,
                                     SharedBudget &task_budget)
    : identity_(identity), audio_(audio), policy_(policy), evaluation_(evaluation), clock_(clock),
      cancellation_(cancellation), budget_(task_budget),
      reader_(identity, audio, budget_, cancellation),
      cache_(identity, audio, reader_, budget_, cancellation, clock) {}
ExtractionSession::ExtractionSession(DeviceIdentity identity, AudioRange audio,
                                     ExtractionPolicy policy, const CacheAssessment &assessment,
                                     const MonotonicClock &clock, const Cancellation &cancellation,
                                     SharedBudget &task_budget)
    : ExtractionSession(identity, audio, policy,
                        assessment.qualified_for(identity) ? *assessment.qualification
                                                           : CacheEvaluation{identity},
                        clock, cancellation, task_budget) {
    if (assessment.identity != identity)
        assessment_error_ = ReadError::StaleIdentity;
    else if (assessment.execution == ProbeExecution::Failed ||
             assessment.execution == ProbeExecution::Cancelled)
        assessment_error_ = assessment.termination == ReadError::None ? ReadError::Protocol
                                                                      : assessment.termination;
    else if (!assessment.qualified_for(identity))
        strategy_ = assessment.suggested_strategy;
}
namespace {
// Borrows one explicitly owned window; no hidden response or ledger ownership.
struct Scheduling {
    Window &w;
    SharedBudget &budget_;
    const Cancellation &cancellation_;
    const MonotonicClock &clock_;
    const ExtractionPolicy &policy_;
    AudioRange audio_;
    const CacheEvaluation &evaluation_;
    CacheReader &cache_;
    DeviceIdentity identity_;
    ExtractionResult &result;
    bool &candidate;
    ReadBackend &backend;
    PcmSink &sink;
    AudioRange track;
    bool fast;
    std::uint32_t cap;
    std::uint32_t block_size;
    CacheStrategy strategy;
    ExtractionResult fail(ReadError error, QualityReason reason, AudioRange range) {
        diagnostic_candidates();
        result.termination = error;
        result.quality = quality_for(error, candidate);
        if (result.quality == Quality::ReadOnly)
            result.quality = Quality::Uncertain;
        result.suspects.push_back({range, reason});
        result.reads = budget_.reads();
        result.recoveries = budget_.recoveries();
        return result;
    }
    bool alignment_failed = false;
    bool speed_attempted = false;
    std::uint32_t medium_errors = 0;
    std::optional<AudioRange> retry_envelope{};
    std::int64_t deadline(AudioRange target) {
        auto value = budget_.deadline().milliseconds;
        for (auto lba = target.begin.value; lba < target.end.value; ++lba) {
            if (checkpoint(budget_, cancellation_, "deadline-scan") != ReadError::None)
                return value;
            value =
                std::min(value, w.deadlines[static_cast<std::size_t>(lba - w.range.begin.value)]);
        }
        return value;
    }
    struct TargetOperation {
        AudioRange target;
        AudioRange request;
        std::uint32_t pass;
        bool extended;
        MonotonicDeadline until;
    };
    ReadError charge_attempts(AudioRange target, std::uint32_t pass, std::int64_t until) {
        auto check = budget_.status(cancellation_);
        if (check != ReadError::None)
            return check;
        if (clock_.now_ms() >= until)
            return ReadError::Deadline;
        for (auto lba = target.begin.value; lba < target.end.value; ++lba) {
            check = checkpoint(budget_, cancellation_, "attempt-scan");
            if (check != ReadError::None)
                return check;
            if (w.attempts[static_cast<std::size_t>(lba - w.range.begin.value)] >=
                policy_.maximum_reads_per_sector)
                return ReadError::ReadLimit;
        }
        if (pass >= 2) {
            check = budget_.consume_recovery(cancellation_);
            if (check != ReadError::None)
                return check;
        }
        for (auto lba = target.begin.value; lba < target.end.value; ++lba) {
            check = checkpoint(budget_, cancellation_, "attempt-increment");
            if (check != ReadError::None)
                return check;
            ++w.attempts[static_cast<std::size_t>(lba - w.range.begin.value)];
        }
        return ReadError::None;
    }
    ReadError ingest(AudioRange target, std::uint32_t pass, bool extended) {
        alignment_failed = false;
        retry_envelope.reset();
        auto check = checkpoint(budget_, cancellation_, "existing-boundary");
        if (check != ReadError::None)
            return check;
        const TargetOperation operation{
            target, layout(audio_, target, pass, extended), pass, extended, {deadline(target)}};
        check = charge_attempts(target, pass, operation.until.milliseconds);
        if (check != ReadError::None)
            return check;
        if (operation.request.end.value - operation.request.begin.value > cap)
            return ReadError::InvalidRange;
        return dispatch_observation(operation);
    }
    ReadError dispatch_observation(const TargetOperation &operation) {
        const auto target = operation.target;
        const auto request = operation.request;
        const auto pass = operation.pass;
        const auto until = operation.until.milliseconds;
        ReadError check = ReadError::None;
        auto read =
            cache_.read(backend, request, evaluation_, pass, operation.until, &result.diagnostics);
        // A failed eviction response is already recorded as eviction, never target I/O.
        const bool target_dispatched =
            read.response.observation.requested_range.begin.value == request.begin.value &&
            read.response.observation.requested_range.end.value == request.end.value;
        const auto last_error = read.response.error;
        auto diagnostic = describe_observation(operation, read);
        check = record_attempt_total(target, diagnostic);
        if (check != ReadError::None) {
            diagnostic.error = check;
            if (target_dispatched && diagnostic.observation.sequence != 0)
                result.diagnostics.append(diagnostic);
            destroy_pcm(read.response, budget_);
            return check;
        }
        if (last_error != ReadError::None) {
            if (target_dispatched && diagnostic.observation.sequence != 0)
                result.diagnostics.append(diagnostic);
            destroy_pcm(read.response, budget_);
            return recover_speed(target, until, last_error);
        }
        DiagnosticScope record_on_exit{result.diagnostics, diagnostic};
        candidate = true;
        // Transfer charged response to the local observation. Alignment rejection
        // destroys it; candidate ingestion either rejects/destroys it or transfers
        // it to Window. No method copies PCM or releases a live reservation.
        Observation o{std::move(read.response), 0, read.epoch};
        read.response.memory_charge = {0};
        return align_observation(operation, o, diagnostic);
    }
    ExtractionDiagnostic describe_observation(const TargetOperation &operation,
                                              const CacheRead &read) {
        const auto target = operation.target;
        const auto pass = operation.pass;
        const auto last_error = read.response.error;
        ExtractionDiagnostic diagnostic;
        diagnostic.action = pass < 2 ? DiagnosticAction::Observe : DiagnosticAction::Recover;
        diagnostic.observation = read.response.observation;
        if (pass >= 2 && w.jobs != 0)
            diagnostic.cause = w.regions[w.cursor % w.jobs].cause;
        else if (last_error != ReadError::None)
            diagnostic.cause = DiagnosticCause::ReadFailure;
        diagnostic.logical_target = target;
        diagnostic.error = last_error;
        diagnostic.backend_error = read.response.backend_error;
        diagnostic.termination_error = read.response.termination_error;
        diagnostic.postcondition_error = read.response.postcondition_error;
        diagnostic.backend_observation = read.response.backend_observation;
        diagnostic.transport = read.response.transport;
        diagnostic.exception = read.response.exception;
        diagnostic.evidence = read.evidence;
        diagnostic.deadline = operation.until;
        return diagnostic;
    }
    ReadError record_attempt_total(AudioRange target, ExtractionDiagnostic &diagnostic) {
        for (auto lba = target.begin.value; lba < target.end.value; ++lba) {
            const auto check = checkpoint(budget_, cancellation_, "diagnostic-attempts");
            if (check != ReadError::None)
                return check;
            diagnostic.maximum_target_attempts =
                std::max(diagnostic.maximum_target_attempts,
                         w.attempts[static_cast<std::size_t>(lba - w.range.begin.value)]);
        }
        return ReadError::None;
    }
    ReadError recover_speed(AudioRange target, std::int64_t until, ReadError error) {
        ReadError check = ReadError::None;
        if (error == ReadError::Medium && ++medium_errors >= 2 && !speed_attempted) {
            speed_attempted = true;
            check = budget_.consume_read(cancellation_);
            if (check != ReadError::None)
                return check;
            ExtractionDiagnostic control;
            control.action = DiagnosticAction::LowerSpeed;
            control.logical_target = target;
            control.deadline = {until};
            const auto start = clock_.now_ms();
            try {
                control.speed = backend.request_lower_speed({identity_, {until}}, cancellation_);
            } catch (const std::bad_alloc &) {
                control.speed.status = SpeedRecoveryStatus::Failed;
                control.error = ReadError::MemoryLimit;
            } catch (...) {
                control.speed.status = SpeedRecoveryStatus::Failed;
            }
            if (control.speed.status != SpeedRecoveryStatus::Accepted &&
                control.speed.status != SpeedRecoveryStatus::Unsupported &&
                control.speed.status != SpeedRecoveryStatus::Failed)
                control.speed.status = SpeedRecoveryStatus::Failed;
            if (control.speed.status == SpeedRecoveryStatus::Accepted &&
                control.speed.requested_kib_per_second == 0)
                control.speed.status = SpeedRecoveryStatus::Failed;
            if (control.speed.status != SpeedRecoveryStatus::Accepted)
                control.speed.requested_kib_per_second = 0;
            control.observation.identity = identity_;
            control.observation.elapsed_ms =
                static_cast<std::uint64_t>(std::max<std::int64_t>(0, clock_.now_ms() - start));
            check = checkpoint(budget_, cancellation_, "existing-boundary");
            if (check == ReadError::None && clock_.now_ms() >= until)
                check = ReadError::Deadline;
            if (check != ReadError::None)
                control.error = check;
            result.diagnostics.append(control);
            if (control.error != ReadError::None)
                return control.error;
        }
        return error;
    }
    struct ReferenceChoice {
        std::size_t index;
        ReadError error{ReadError::None};
    };
    ReferenceChoice choose_reference(AudioRange request) {
        std::size_t reference = w.count;
        ReadError check = ReadError::None;
        // Prefer a response whose payload covers the target, then a guarded overlap.
        std::int64_t best = 0;
        for (std::size_t i = 0; i < w.count; ++i) {
            check = checkpoint(budget_, cancellation_, "existing-boundary");
            if (check != ReadError::None)
                return {reference, check};
            const auto r = w.observations[i].response.observation.requested_range;
            const auto overlap = std::min(r.end.value, request.end.value) -
                                 std::max(r.begin.value, request.begin.value);
            if (overlap > best) {
                best = overlap;
                reference = i;
            }
        }
        return {reference};
    }
    ReadError align_observation(const TargetOperation &operation, Observation &o,
                                ExtractionDiagnostic &diagnostic) {
        const auto target = operation.target;
        const auto request = operation.request;
        const auto pass = operation.pass;
        const auto extended = operation.extended;
        const auto until = operation.until.milliseconds;
        const auto reference = choose_reference(request);
        if (reference.error != ReadError::None) {
            destroy_pcm(o.response, budget_);
            return reference.error;
        }
        if (!fast && reference.index != w.count) {
            const auto &ref = w.observations[reference.index];
            const auto r = ref.response.observation.requested_range;
            auto anchor = target;
            if (!contains(r, anchor)) {
                const auto begin = std::max(r.begin.value, request.begin.value);
                const auto end = std::min(r.end.value, request.end.value);
                if (end - begin <= 4) {
                    destroy_pcm(o.response, budget_);
                    return ReadError::ReadLimit;
                }
                anchor = {{begin + 2}, {end - 2}};
            }
            const auto aligned =
                align_pcm(ref.response.pcm, r, o.response.pcm, request, anchor,
                          static_cast<std::uint32_t>(std::min<std::uint64_t>(
                              extended ? 1176 : 588, policy_.alignment_window.value)),
                          cancellation_, policy_.cancellation_check_frames, &clock_,
                          MonotonicDeadline{until});
            if (aligned.error != ReadError::None) {
                diagnostic.error = aligned.error;
                destroy_pcm(o.response, budget_);
                return aligned.error;
            }
            if (!aligned.acceptable) {
                destroy_pcm(o.response, budget_);
                alignment_failed = true;
                if (pass < 2)
                    w.enqueue(target, true, DiagnosticCause::Alignment);
                return ReadError::None;
            }
            diagnostic.single_sided = aligned.single_sided;
            o.shift = ref.shift + aligned.shift_frames;
            diagnostic.shift_frames = o.shift;
            result.alignment_ambiguous = result.alignment_ambiguous || aligned.ambiguous;
            if (pass < 2 && aligned.differences)
                w.enqueue(*aligned.differences, false, DiagnosticCause::Difference);
            if (aligned.differences || pass >= 2) {
                const auto error = compare_guards(o, request, aligned.differences);
                if (error != ReadError::None) {
                    destroy_pcm(o.response, budget_);
                    return error;
                }
            }
        }
        return ingest_candidates(o, target, pass, diagnostic);
    }
    ReadError compare_guards(const Observation &o, AudioRange request,
                             std::optional<AudioRange> differences) {
        ReadError check = ReadError::None;
        // Compare against selected PCM, not an old minority reference. Guard
        // disagreements mark uncertainty but never earn an independent target vote.
        for (auto lba = std::max(w.range.begin.value, request.begin.value);
             lba < std::min(w.range.end.value, request.end.value); ++lba) {
            check = checkpoint(budget_, cancellation_, "existing-boundary");
            if (check != ReadError::None)
                return check;
            auto &sector = w.sectors[static_cast<std::size_t>(lba - w.range.begin.value)];
            const auto data = mapped(o, lba, 0, bytes_per_sector);
            if (!data || !sector.accepted(policy_.publication_policy) ||
                std::equal(sector.winner(policy_.publication_policy).begin(),
                           sector.winner(policy_.publication_policy).end(), data))
                continue;
            sector.observe(data, 0, policy_.maximum_candidates);
            sink.observed_position_evidence({{lba}, true, false, RecoveryBasis::None});
            result.observed_conflict = true;
            const AudioRange changed{{std::max(w.range.begin.value, lba - 1)},
                                     {std::min(w.range.end.value, lba + 2)}};
            if (!retry_envelope)
                retry_envelope = changed;
            else {
                retry_envelope->begin.value =
                    std::min(retry_envelope->begin.value, changed.begin.value);
                retry_envelope->end.value = std::max(retry_envelope->end.value, changed.end.value);
            }
        }
        if (retry_envelope && differences) {
            retry_envelope->begin.value =
                std::max(w.range.begin.value,
                         std::min(retry_envelope->begin.value, differences->begin.value));
            retry_envelope->end.value = std::min(
                w.range.end.value, std::max(retry_envelope->end.value, differences->end.value));
        }
        return ReadError::None;
    }
    ReadError ingest_candidates(Observation &o, AudioRange target, std::uint32_t pass,
                                ExtractionDiagnostic &diagnostic) {
        ReadError check = ReadError::None;
        for (auto lba = target.begin.value; lba < target.end.value; ++lba) {
            check = checkpoint(budget_, cancellation_, "target-consensus");
            if (check != ReadError::None) {
                destroy_pcm(o.response, budget_);
                return check;
            }
            const auto data = mapped(o, lba, 0, bytes_per_sector);
            if (!data) {
                destroy_pcm(o.response, budget_);
                alignment_failed = true;
                if (pass < 2)
                    w.enqueue(target, true, DiagnosticCause::Alignment);
                return ReadError::None;
            }
            const auto i = static_cast<std::size_t>(lba - w.range.begin.value);
            if (fast)
                std::copy_n(data, bytes_per_sector, w.output.data() + i * bytes_per_sector);
            else {
                w.sectors[i].observe_observation(data, o.response.observation_sequence, o.epoch,
                                                 policy_.maximum_candidates);
                if (w.sectors[i].conflicted()) {
                    sink.observed_position_evidence({{lba}, true, false, RecoveryBasis::None});
                    result.observed_conflict = true;
                }
            }
        }
        if (w.count == w.observations.size()) {
            destroy_pcm(o.response, budget_);
            return ReadError::MemoryLimit;
        }
        diagnostic.mapped = true;
        w.observations[w.count++] = std::move(o);
        o.response.memory_charge = {0};
        return ReadError::None;
    }
    void diagnostic_candidates() noexcept {
        if (!sink.wants_candidate_diagnostics())
            return;
        for (auto lba = w.range.begin.value; lba < w.range.end.value; ++lba) {
            const auto i = static_cast<std::size_t>(lba - w.range.begin.value);
            std::array<std::uint64_t, capacity * 8> observations{}, epochs{};
            std::uint32_t observation_count = 0, epoch_count = 0;
            const bool present = i > 0;
            if (present) {
                for (std::size_t k = 0; k < w.count; ++k) {
                    const auto &o = w.observations[k];
                    const auto left = mapped(o, lba, -256, 1024);
                    const auto right = mapped(o, lba, 0, 1024);
                    if (!left || !right ||
                        !std::equal(left, left + 1024,
                                    w.sectors[i - 1].winner(policy_.publication_policy).end() - 1024) ||
                        !std::equal(right, right + 1024,
                                    w.sectors[i].winner(policy_.publication_policy).begin()))
                        continue;
                    const auto add = [](auto &values, auto &count, std::uint64_t value) {
                        if (value && std::find(values.begin(), values.begin() + count, value) ==
                                         values.begin() + count && count < values.size())
                            values[count++] = value;
                    };
                    add(observations, observation_count, o.response.observation_sequence);
                    add(epochs, epoch_count, o.epoch);
                }
            }
            sink.candidate_diagnostic({lba}, w.sectors[i].support(policy_.publication_policy),
                                      observation_count, epoch_count, present);
        }
    }
    bool seam_ok(std::int64_t lba) {
        return seam_ok(lba, policy_.publication_policy);
    }
    bool seam_ok(std::int64_t lba, PublicationPolicy publication) {
        return seam_supports(lba, publication, publication);
    }
    bool seam_supports(std::int64_t lba, PublicationPolicy selected,
                       PublicationPolicy support_policy) {
        const auto i = static_cast<std::size_t>(lba - w.range.begin.value);
        if (!w.sectors[i - 1].accepted(selected) || !w.sectors[i].accepted(selected))
            return false;
        std::array<std::uint64_t, 2> epochs{};
        std::size_t votes = 0;
        for (std::size_t k = 0; k < w.count; ++k) {
            if (checkpoint(budget_, cancellation_, "existing-boundary") != ReadError::None)
                return false;
            const auto &o = w.observations[k];
            const auto left = mapped(o, lba, -256, 1024);
            const auto right = mapped(o, lba, 0, 1024);
            const auto support = support_policy == PublicationPolicy::RequireQualifiedCache
                                     ? o.epoch
                                     : o.response.observation_sequence;
            if (!left || !right || support == 0)
                continue;
            if (std::equal(left, left + 1024, w.sectors[i - 1].winner(selected).end() - 1024) &&
                std::equal(right, right + 1024, w.sectors[i].winner(selected).begin()) &&
                std::find(epochs.begin(), epochs.begin() + static_cast<std::ptrdiff_t>(votes),
                          support) == epochs.begin() + static_cast<std::ptrdiff_t>(votes)) {
                epochs[votes++] = support;
                if (votes == 2)
                    return true;
            }
        }
        return false;
    }
    bool resolved(AudioRange region) {
        for (auto lba = region.begin.value; lba < region.end.value; ++lba) {
            if (checkpoint(budget_, cancellation_, "resolved-sector") != ReadError::None ||
                !w.sectors[static_cast<std::size_t>(lba - w.range.begin.value)].accepted(
                    policy_.publication_policy))
                return false;
        }
        for (auto lba = std::max(w.range.begin.value + 1, region.begin.value);
             lba < std::min(w.range.end.value, region.end.value + 1); ++lba) {
            if (checkpoint(budget_, cancellation_, "resolved-seam") != ReadError::None ||
                !seam_ok(lba))
                return false;
        }
        return true;
    }
    static bool recoverable(ReadError e) {
        return e == ReadError::Medium || e == ReadError::ShortRead || e == ReadError::Timeout;
    }
    struct Prefill {
        std::array<AudioRange, 8> blocks{};
        std::size_t count{0};
    };
    std::optional<ExtractionResult> prefill(std::int64_t &position, Prefill &batch) {
        auto &blocks = batch.blocks;
        auto &blocks_count = batch.count;
        ReadError status = ReadError::None;
        status = checkpoint(budget_, cancellation_, "window-start");
        if (status != ReadError::None)
            return fail(status, QualityReason::ResourceExhausted, track);
        if (w.range.begin.value == w.range.end.value)
            w.range.begin.value = position;
        const auto until =
            clock_.now_ms() + static_cast<std::int64_t>(
                                  std::min(policy_.local_recovery_time_ms, budget_.remaining_ms()));
        const auto window_sectors =
            static_cast<std::int64_t>((fast ? 1U : policy_.maximum_window_blocks) * block_size);
        while (position < track.end.value && position - w.range.begin.value < window_sectors) {
            const auto end = std::min(
                {track.end.value, position + block_size, w.range.begin.value + window_sectors});
            blocks[blocks_count++] = {{position}, {end}};
            for (auto lba = position; lba < end; ++lba) {
                status = checkpoint(budget_, cancellation_, "deadline-init");
                if (status != ReadError::None)
                    return fail(status, QualityReason::ResourceExhausted, track);
                w.deadlines[static_cast<std::size_t>(lba - w.range.begin.value)] = until;
            }
            position = end;
        }
        if (blocks_count == 0)
            return fail(ReadError::InvalidRange, QualityReason::BoundaryContextMissing, w.range);
        w.range.end.value = position;
        bool medium_initial = false;
        for (std::uint32_t pass = 0;
             pass < (fast ? 1U : std::min(2U, policy_.maximum_reads_per_sector)); ++pass) {
            if (medium_initial)
                break;
            if (!fast && pass > 0 && strategy == CacheStrategy::HeuristicRemoteRead) {
                status =
                    cache_.heuristic_remote(backend, w.range, pass, {deadline(w.range)}, result);
                if (status != ReadError::None)
                    return fail(status, QualityReason::DeviceFailure, w.range);
            }
            for (std::size_t b = 0; b < blocks_count; ++b) {
                status = ingest(blocks[b], pass, false);
                if (fast && status != ReadError::None)
                    return fail(status, QualityReason::DeviceFailure, blocks[b]);
                if (recoverable(status)) {
                    w.enqueue(blocks[b], false, DiagnosticCause::ReadFailure);
                    if (status == ReadError::Medium && pass == 0) {
                        medium_initial = true;
                        for (std::size_t j = 0; j < w.jobs; ++j) {
                            status = checkpoint(budget_, cancellation_, "initial-shrink");
                            if (status != ReadError::None)
                                return fail(status, QualityReason::ResourceExhausted, track);
                            w.regions[j].chunk = 4;
                        }
                        blocks_count = b + 1;
                        position = blocks[b].end.value;
                        w.range.end.value = position;
                        break;
                    }
                } else if (status != ReadError::None)
                    return fail(status, QualityReason::DeviceFailure, blocks[b]);
            }
        }
        return std::nullopt;
    }
    std::optional<ExtractionResult> seed_regions() {
        ReadError status = ReadError::None;
        {
            for (auto lba = w.range.begin.value; lba < w.range.end.value; ++lba) {
                status = checkpoint(budget_, cancellation_, "sector-scan");
                if (status != ReadError::None)
                    return fail(status, QualityReason::ResourceExhausted, w.range);
                if (!w.sectors[static_cast<std::size_t>(lba - w.range.begin.value)].accepted(
                        policy_.publication_policy)) {
                    bool covered = false;
                    for (std::size_t i = 0; i < w.jobs; ++i) {
                        status = checkpoint(budget_, cancellation_, "covered-scan");
                        if (status != ReadError::None)
                            return fail(status, QualityReason::ResourceExhausted, w.range);
                        covered = covered || (w.regions[i].range.begin.value <= lba &&
                                              lba < w.regions[i].range.end.value);
                    }
                    if (!covered)
                        w.enqueue({{lba - 1}, {lba + 2}});
                }
            }
            for (auto lba = w.range.begin.value + 1; lba < w.range.end.value; ++lba) {
                status = checkpoint(budget_, cancellation_, "seam-seed");
                if (status != ReadError::None)
                    return fail(status, QualityReason::ResourceExhausted, w.range);
                if (w.sectors[static_cast<std::size_t>(lba - w.range.begin.value - 1)].accepted(
                        policy_.publication_policy) &&
                    w.sectors[static_cast<std::size_t>(lba - w.range.begin.value)].accepted(
                        policy_.publication_policy) &&
                    !seam_ok(lba)) {
                    status = budget_.status(cancellation_);
                    if (status != ReadError::None)
                        return fail(status, QualityReason::ResourceExhausted, w.range);
                    w.enqueue({{lba - 1}, {lba + 1}}, false, DiagnosticCause::Seam);
                }
            }
        }
        return std::nullopt;
    }
    std::optional<ExtractionResult> retire_region(const Region &region) {
        auto status = checkpoint(budget_, cancellation_, "region-retire");
        if (status != ReadError::None)
            return fail(status, QualityReason::ResourceExhausted, w.range);
        w.record(DiagnosticAction::RegionRetire, region.range, DiagnosticCause::Resolved);
        for (std::size_t i = w.cursor + 1; i < w.jobs; ++i) {
            status = checkpoint(budget_, cancellation_, "region-retire-shift");
            if (status != ReadError::None)
                return fail(status, QualityReason::ResourceExhausted, w.range);
            w.regions[i - 1] = w.regions[i];
        }
        --w.jobs;
        return std::nullopt;
    }
    std::optional<ExtractionResult> recover_regions() {
        ReadError status = ReadError::None;
        std::uint32_t pass = 2;
        while (w.jobs != 0) {
            status = checkpoint(budget_, cancellation_, "existing-boundary");
            if (status != ReadError::None)
                return fail(status, QualityReason::ResourceExhausted, w.range);
            w.cursor %= w.jobs;
            auto region = w.regions[w.cursor];
            if (resolved(region.range)) {
                if (auto failure = retire_region(region))
                    return failure;
                continue;
            }
            if (auto failure = dispatch_region(region, pass))
                return failure;
        }
        return std::nullopt;
    }
    std::optional<ExtractionResult> dispatch_region(Region region, std::uint32_t &pass) {
        ReadError status = ReadError::None;
        if (region.extended && cap <= 16)
            return fail(ReadError::InvalidRange, QualityReason::BoundaryContextMissing,
                        region.range);
        const auto size = std::min(region.chunk, cap - (region.extended ? 16U : 8U));
        if (size == 0)
            return fail(ReadError::InvalidRange, QualityReason::BoundaryContextMissing,
                        region.range);
        AudioRange target{{region.next}, {std::min(region.range.end.value, region.next + size)}};
        if (target.begin.value != region.range.begin.value ||
            target.end.value != region.range.end.value)
            w.record(DiagnosticAction::RegionSplit, target, DiagnosticCause::ChunkSubdivision);
        status = ingest(target, pass++, region.extended);
        if (recoverable(status)) {
            region.chunk = region.chunk > 4 ? 4 : 1;
            region.next = target.begin.value;
        } else if (status != ReadError::None)
            return fail(status, QualityReason::ResourceExhausted, region.range);
        else {
            region.next = target.end.value == region.range.end.value ? region.range.begin.value
                                                                     : target.end.value;
            if (alignment_failed) {
                region.extended = true;
                region.next = target.begin.value;
            }
        }
        // No job may monopolize retries: advance to the next distinct unresolved region.
        w.regions[w.cursor] = region;
        ++w.cursor;
        if (retry_envelope) {
            w.enqueue(*retry_envelope, false, DiagnosticCause::Difference);
            // A merged active job is appended; service other jobs first.
            w.cursor = 0;
        }
        return std::nullopt;
    }
    // A sector's provenance covers its incident seams, not just its own votes.
    // The committed-left boundary travels with the retained tail.
    bool position_qualified(std::int64_t lba) {
        const auto i = static_cast<std::size_t>(lba - w.range.begin.value);
        const auto &sector = w.sectors[i];
        return sector.accepted() && sector.winner() == sector.winner(policy_.publication_policy) &&
               (i == 0 ? (!w.incoming_seam_present ||
                          (w.incoming_seam_qualified &&
                           std::equal(w.incoming_selected_prefix.begin(),
                                      w.incoming_selected_prefix.end(),
                                      sector.winner(policy_.publication_policy).begin())))
                       : seam_supports(lba, policy_.publication_policy,
                                       PublicationPolicy::RequireQualifiedCache)) &&
               (lba + 1 == w.range.end.value ||
                seam_supports(lba + 1, policy_.publication_policy,
                              PublicationPolicy::RequireQualifiedCache));
    }
    std::optional<ExtractionResult> assemble_output() {
        ReadError status = ReadError::None;
        if (!resolved(w.range)) {
            status = checkpoint(budget_, cancellation_, "resolved-status");
            return fail(status == ReadError::None ? ReadError::ReadLimit : status,
                        QualityReason::ConflictingCandidates, w.range);
        }
        for (auto lba = w.range.begin.value; lba < w.range.end.value; ++lba) {
            status = checkpoint(budget_, cancellation_, "sector-scan");
            if (status != ReadError::None)
                return fail(status, QualityReason::ResourceExhausted, w.range);
            const auto i = static_cast<std::size_t>(lba - w.range.begin.value);
            const auto &sector = w.sectors[i];
            const bool qualified = position_qualified(lba);
            result.cache_qualified_output = result.cache_qualified_output && qualified;
            result.observed_conflict = result.observed_conflict || sector.conflicted();
            std::copy(w.sectors[i].winner(policy_.publication_policy).begin(),
                      w.sectors[i].winner(policy_.publication_policy).end(),
                      w.output.data() + i * bytes_per_sector);
        }
        return std::nullopt;
    }
    std::optional<ExtractionResult> validate_regions() {
        if (fast)
            return std::nullopt;
        if (auto failure = seed_regions())
            return failure;
        if (auto failure = recover_regions())
            return failure;
        diagnostic_candidates();
        return assemble_output();
    }
    std::optional<ExtractionResult> publish_tail(std::int64_t position, const Prefill &batch) {
        ReadError status = ReadError::None;
        const auto &blocks = batch.blocks;
        const auto blocks_count = batch.count;
        // Retain the complete last payload until the next block's overlap and
        // seams validate. Policy requires capacity for both tail and new payload.
        const auto commit_end =
            position == track.end.value || fast ? position : blocks[blocks_count - 1].begin.value;
        AudioRange committed{w.range.begin, {commit_end}};
        status = checkpoint(budget_, cancellation_, "existing-boundary");
        if (status != ReadError::None)
            return fail(status, QualityReason::ResourceExhausted, committed);
        if (committed.begin.value < committed.end.value) {
            try {
                status = sink.append(committed, w.output.data(), *pcm_bytes(committed));
            } catch (const std::bad_alloc &) {
                status = ReadError::MemoryLimit;
            } catch (...) {
                status = ReadError::Protocol;
            }
            const auto after_append = checkpoint(budget_, cancellation_, "existing-boundary");
            if (after_append != ReadError::None)
                status = after_append;
            if (status != ReadError::None)
                return fail(status, QualityReason::DeviceFailure, committed);
        }
        if (!fast) {
            for (auto lba = committed.begin.value; lba < committed.end.value; ++lba) {
                status = checkpoint(budget_, cancellation_, "position-evidence");
                if (status != ReadError::None)
                    return fail(status, QualityReason::ResourceExhausted, committed);
                const auto &sector = w.sectors[static_cast<std::size_t>(lba - w.range.begin.value)];
                const bool observed = sector.conflicted();
                const bool qualified = position_qualified(lba);
                sink.position_evidence({{lba},
                                        observed,
                                        observed,
                                        !observed   ? RecoveryBasis::None
                                        : qualified ? RecoveryBasis::QualifiedEpochs
                                                    : RecoveryBasis::LocalObservations});
                sink.accepted_position_evidence({{lba},
                                                 observed,
                                                 observed,
                                                 qualified ? RecoveryBasis::QualifiedEpochs
                                                           : RecoveryBasis::LocalObservations});
            }
        }
        if (!fast && commit_end > w.range.begin.value && commit_end < w.range.end.value) {
            w.incoming_seam_present = true;
            w.incoming_seam_qualified = seam_supports(commit_end, policy_.publication_policy,
                                                      PublicationPolicy::RequireQualifiedCache);
            const auto &selected =
                w.sectors[static_cast<std::size_t>(commit_end - w.range.begin.value)].winner(
                    policy_.publication_policy);
            std::copy_n(selected.begin(), w.incoming_selected_prefix.size(),
                        w.incoming_selected_prefix.begin());
        }
        const auto removed = static_cast<std::size_t>(commit_end - w.range.begin.value);
        const auto remaining = static_cast<std::size_t>(w.range.end.value - commit_end);
        for (std::size_t i = 0; i < remaining; ++i) {
            status = checkpoint(budget_, cancellation_, "tail-transfer");
            if (status != ReadError::None)
                return fail(status, QualityReason::ResourceExhausted, w.range);
            w.sectors[i] = w.sectors[i + removed];
            w.attempts[i] = w.attempts[i + removed];
            w.deadlines[i] = w.deadlines[i + removed];
        }
        for (std::size_t i = remaining; i < capacity; ++i) {
            status = checkpoint(budget_, cancellation_, "tail-clear");
            if (status != ReadError::None)
                return fail(status, QualityReason::ResourceExhausted, w.range);
            w.sectors[i] = SectorConsensus{};
            w.attempts[i] = 0;
            w.deadlines[i] = 0;
        }
        std::size_t kept = 0;
        for (std::size_t i = 0; i < w.count; ++i) {
            status = checkpoint(budget_, cancellation_, "observation-compaction");
            if (status != ReadError::None)
                return fail(status, QualityReason::ResourceExhausted, w.range);
            auto &o = w.observations[i];
            const auto r = o.response.observation.requested_range;
            if (remaining != 0 && r.end.value > commit_end && r.begin.value < position) {
                if (kept != i) {
                    w.observations[kept] = std::move(o);
                    o.response.memory_charge = {0};
                }
                ++kept;
            } else
                destroy_pcm(o.response, budget_);
        }
        w.count = kept;
        w.range.begin.value = commit_end;
        return std::nullopt;
    }
    ExtractionResult run() {
        auto position = track.begin.value;
        while (position < track.end.value) {
            Prefill batch;
            if (auto failure = prefill(position, batch))
                return *failure;
            if (auto failure = validate_regions())
                return *failure;
            if (auto failure = publish_tail(position, batch))
                return *failure;
        }
        result.all_compared = !fast;
        result.quality = fast                            ? Quality::ReadOnly
                         : result.cache_qualified_output ? Quality::LocallyConsistent
                                                         : Quality::LocalObservationConsistent;
        if (!fast) {
            result.consistency = result.observed_conflict
                                     ? LocalConsistency::RecoveredByLocalConsensus
                                     : LocalConsistency::NoObservedDiscrepancy;
            if (result.observed_conflict)
                result.recovery_basis = result.cache_qualified_output
                                            ? RecoveryBasis::QualifiedEpochs
                                            : RecoveryBasis::LocalObservations;
        }
        result.reads = budget_.reads();
        result.recoveries = budget_.recoveries();
        return result;
    }
};
} // namespace
ExtractionResult ExtractionSession::extract(ReadBackend &backend, AudioRange track, PcmSink &sink,
                                            bool fast) {
    ExtractionResult result;
    result.output_range = track;
    bool candidate = false;
    auto fail = [&](ReadError error, QualityReason reason, AudioRange range) {
        result.termination = error;
        result.quality = quality_for(error, candidate);
        if (result.quality == Quality::ReadOnly)
            result.quality = Quality::Uncertain;
        result.suspects.push_back({range, reason});
        result.reads = budget_.reads();
        result.recoveries = budget_.recoveries();
        return result;
    };
    const auto policy_error = policy_.validate();
    if (policy_error != ReadError::None)
        return fail(policy_error, QualityReason::ResourceExhausted, track);
    if (assessment_error_ != ReadError::None)
        return fail(assessment_error_, QualityReason::DeviceFailure, track);
    if (used_ || !contains(audio_, track))
        return fail(ReadError::InvalidRange, QualityReason::DeviceFailure, track);
    used_ = true;
    auto status = checkpoint(budget_, cancellation_, "existing-boundary");
    if (status != ReadError::None)
        return fail(status, QualityReason::ResourceExhausted, track);
    result.publication_policy = policy_.publication_policy;
    result.cache_state = evaluation_.state;
    if (!fast && policy_.publication_policy == PublicationPolicy::RequireQualifiedCache &&
        (evaluation_.identity != identity_ || evaluation_.method_key == 0 ||
         (evaluation_.state != CacheState::EvaluatedNonCaching &&
          evaluation_.state != CacheState::EvaluatedEviction))) {
        candidate = true;
        return fail(ReadError::None, QualityReason::CacheIndependenceUnknown, track);
    }
    const auto cap = backend.maximum_sectors().value;
    if (cap <= 8)
        return fail(ReadError::InvalidRange, QualityReason::BoundaryContextMissing, track);
    const auto block_size = std::min(16U, cap - 8);
    Reservation working(budget_,
                        {sizeof(Window) + sizeof(SectorConsensus) + sizeof(Observation) +
                         sizeof(Region) + sizeof(Scheduling) + sizeof(Scheduling::TargetOperation) +
                         sizeof(Scheduling::ReferenceChoice) + sizeof(Scheduling::Prefill) +
                         2 * sizeof(ExtractionDiagnostic) + sizeof(SpeedRecoveryResponse) +
                         4 * sizeof(ExtractionResult) +
                         2 * sizeof(std::array<std::uint64_t, capacity * 8>) + 32768});
    if (!working.valid()) {
        candidate = true;
        return fail(ReadError::MemoryLimit, QualityReason::ResourceExhausted, track);
    }
    std::unique_ptr<Window> owner;
    try {
        owner = std::make_unique<Window>(budget_, result.diagnostics, cancellation_);
    } catch (const std::bad_alloc &) {
        candidate = true;
        return fail(ReadError::MemoryLimit, QualityReason::ResourceExhausted, track);
    }
    Scheduling scheduling{*owner,      budget_, cancellation_, clock_, policy_,    audio_,
                          evaluation_, cache_,  identity_,     result, candidate,  backend,
                          sink,        track,   fast,          cap,    block_size, strategy_};
    return scheduling.run();
}
} // namespace open2352
