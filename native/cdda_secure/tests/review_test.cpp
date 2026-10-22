// SPDX-License-Identifier: Apache-2.0
#include "open2352/extraction.hpp"
#include "simulated_backend.hpp"
#include <algorithm>
#include <iostream>
#include <limits>
#include <new>
#include <stdexcept>
#include <string>
#include <type_traits>

using namespace open2352;
using namespace test_support;
static void require(bool value, const char *message) {
    if (!value) {
        throw std::runtime_error(message);
    }
}
static constexpr DeviceIdentity identity{1, 2, 3, 4};
static constexpr AudioRange block{{12}, {14}};
template <typename T>
static auto transport_context(T &response, int)
    -> decltype(response.transport.native_code = 17, void()) {
    response.transport.native_code = 17;
    response.transport.recovery_attempted = true;
    response.transport.recovery_succeeded = false;
    response.transport.recovery_code = 23;
}
template <typename T> static void transport_context(T &, long) {}
class ReviewBackend final : public ReadBackend {
  public:
    VirtualClock &clock;
    Cancellation &cancel;
    ReadError cause{ReadError::None};
    int changed_identity{0};
    int malformed{0};
    int exception{0};
    bool late_cancel{false};
    bool late_deadline{false};
    unsigned calls{0};
    ReviewBackend(VirtualClock &clock, Cancellation &cancel) : clock(clock), cancel(cancel) {}
    SectorCount maximum_sectors() const noexcept override {
        return {24};
    }
    ReadResponse read_once(const ReadRequest &request, const Cancellation &) override {
        ++calls;
        if (late_cancel) {
            cancel.cancel();
        }
        if (late_deadline) {
            clock.time = request.deadline.milliseconds;
        }
        if (exception == 1) {
            throw std::runtime_error("backend violation");
        }
        if (exception == 2) {
            throw std::bad_alloc();
        }
        ReadResponse result;
        result.error = cause;
        transport_context(result, 0);
        result.observation = {request.range, request.identity,    request.sequence,
                              request.pass,  request.cache_epoch, 3};
        if (changed_identity == 1) {
            ++result.observation.identity.device_key;
        }
        if (changed_identity == 2) {
            ++result.observation.identity.firmware_key;
        }
        if (changed_identity == 3) {
            ++result.observation.identity.bridge_key;
        }
        if (changed_identity == 4) {
            ++result.observation.identity.media_generation;
        }
        if (malformed == 1) {
            ++result.observation.requested_range.begin.value;
        }
        if (malformed == 2) {
            ++result.observation.requested_range.end.value;
        }
        if (malformed == 3) {
            ++result.observation.sequence;
        }
        if (malformed == 4) {
            ++result.observation.pass;
        }
        if (malformed == 5) {
            ++result.observation.cache_epoch;
        }
        result.pcm.resize(4704);
        if (malformed == 6) {
            result.pcm.reserve(4705);
        }
        return result;
    }
};
// Detect the missing diagnostics contract without making RED a compilation error.
template <typename T, typename = void> struct HasDiagnostics : std::false_type {};
template <typename T>
struct HasDiagnostics<T, std::void_t<decltype(T{}.backend_error), decltype(T{}.postcondition_error),
                                     decltype(T{}.backend_observation), decltype(T{}.exception),
                                     decltype(T{}.transport)>> : std::true_type {};
template <typename T>
static void diagnostics(const T &response, ReadError cause, ReadError postcondition) {
    if constexpr (HasDiagnostics<T>::value) {
        require(response.backend_error == cause, "backend cause survives outward precedence");
        require(response.transport.native_code == 17 && response.transport.recovery_attempted &&
                    !response.transport.recovery_succeeded &&
                    response.transport.recovery_code == 23,
                "structured transport recovery context preserved");
        require(response.postcondition_error == postcondition, "postcondition recorded separately");
        require(response.backend_observation.has_value(), "raw backend observation preserved");
        require(response.observation.sequence == 2 && response.observation.pass == 7 &&
                    response.observation.cache_epoch == 9,
                "charged request remains traceable");
    } else {
        require(false, "response lacks separate backend/postcondition diagnostics");
    }
}
template <typename T>
static void invalidation_diagnostics(const T &response, ReadError cause, int changed_identity) {
    if constexpr (HasDiagnostics<T>::value) {
        require(response.backend_error == cause, "media backend cause retained during termination");
        require(response.postcondition_error ==
                    (changed_identity ? ReadError::StaleIdentity : ReadError::None),
                "identity postcondition retained during termination");
    } else {
        require(false, "invalidation lacks independent cause diagnostics");
    }
}
template <typename T> static void exception_diagnostics(const T &response, int kind) {
    if constexpr (HasDiagnostics<T>::value) {
        require(static_cast<int>(response.exception) == kind, "exception type preserved");
        require(!response.backend_observation, "exception cannot fabricate backend observation");
        require(response.backend_error == ReadError::None,
                "exception is not a returned backend error");
    } else {
        require(false, "response lacks exception diagnostics");
    }
}
static void set_policy_field(ExtractionPolicy &policy, int field, std::uint64_t value) {
    switch (field) {
    case 0:
        policy.maximum_reads = static_cast<std::uint32_t>(value);
        break;
    case 1:
        policy.maximum_local_recoveries = static_cast<std::uint32_t>(value);
        break;
    case 2:
        policy.maximum_reads_per_sector = static_cast<std::uint32_t>(value);
        break;
    case 3:
        policy.total_time_ms = value;
        break;
    case 4:
        policy.local_recovery_time_ms = value;
        break;
    case 5:
        policy.maximum_memory = {value};
        break;
    case 6:
        policy.alignment_window = {value};
        break;
    case 7:
        policy.cancellation_check_frames = static_cast<std::uint32_t>(value);
        break;
    case 8:
        policy.maximum_candidates = static_cast<std::uint32_t>(value);
        break;
    case 9:
        policy.maximum_window_blocks = static_cast<std::uint32_t>(value);
        break;
    }
}
template <typename T> static void extraction_layers(const T &record, int kind, bool terminated) {
    if constexpr (HasDiagnostics<T>::value) {
        require(record.exception == (kind == 2   ? BackendException::AllocationFailure
                                     : kind == 1 ? BackendException::ContractViolation
                                                 : BackendException::None),
                "public exception category");
        require(record.backend_error == (kind == 0 ? ReadError::Medium : ReadError::None),
                "public backend cause");
        require(record.termination_error == (terminated ? ReadError::Cancelled : ReadError::None),
                "public independent termination layer");
        require(record.postcondition_error == (kind == 0   ? ReadError::MalformedResponse
                                               : kind == 1 ? ReadError::Protocol
                                                           : ReadError::MemoryLimit),
                "public independent postcondition layer");
        if (kind == 0) {
            require(record.transport.native_code == 17 && record.transport.recovery_attempted &&
                        !record.transport.recovery_succeeded &&
                        record.transport.recovery_code == 23,
                    "public failed transport recovery codes");
            require(record.backend_observation &&
                        record.backend_observation->pass == record.observation.pass + 1,
                    "public raw malformed observation");
        } else {
            require(!record.backend_observation,
                    "public exception has no fabricated raw observation");
        }
    } else {
        require(false, "extraction drops layered backend diagnostics");
    }
}
static void run(const std::string &name) {
    if (name == "BOUNDARY_EVIDENCE") {
        struct EmptySink final : PcmSink {
            ReadError append(AudioRange, const std::uint8_t *, ByteCount) override {
                return ReadError::None;
            }
        } sink;
        for (const AudioRange payload : {AudioRange{{0}, {1}}, AudioRange{{199}, {200}}}) {
            VirtualClock clock;
            Cancellation cancel;
            SimulatedBackend backend(clock);
            ExtractionSession session(identity, {{0}, {200}}, {},
                                      {identity, CacheState::EvaluatedNonCaching, 1}, clock,
                                      cancel);
            const auto result = session.extract(backend, payload, sink);
            require(result.quality == Quality::LocallyConsistent, "boundary locally consistent");
            bool found = false;
            for (const auto &record : result.diagnostics)
                found =
                    found || (record.mapped && record.observation.pass == 1 && record.single_sided);
            require(found, "first/last public single-sided evidence missing");
            require(session.memory_used().value == 0, "boundary evidence cleanup");
        }
        return;
    }
    if (name == "EXTRACTION_LAYERS") {
        struct EmptySink final : PcmSink {
            unsigned calls{0};
            ReadError append(AudioRange, const std::uint8_t *, ByteCount) override {
                ++calls;
                return ReadError::None;
            }
        };
        for (bool eviction : {false, true}) {
            for (int kind : {0, 1, 2}) {
                for (bool terminated : {false, true}) {
                    VirtualClock clock;
                    Cancellation cancel;
                    ReviewBackend backend(clock, cancel);
                    backend.cause = ReadError::Medium;
                    backend.malformed = 4;
                    backend.exception = kind;
                    backend.late_cancel = terminated;
                    CacheEvaluation model{identity,
                                          eviction ? CacheState::EvaluatedEviction
                                                   : CacheState::EvaluatedNonCaching,
                                          1};
                    model.cache_bound = {1};
                    ExtractionSession session(identity, {{0}, {200}}, {}, model, clock, cancel);
                    EmptySink sink;
                    const auto result = session.extract(backend, {{60}, {76}}, sink);
                    require(result.diagnostics.size() == 1 && backend.calls == 1 &&
                                sink.calls == 0 && session.memory_used().value == 0,
                            "failed public dispatch is bounded and cleaned");
                    const auto &record = *result.diagnostics.begin();
                    require(record.action ==
                                (eviction ? DiagnosticAction::Evict : DiagnosticAction::Observe),
                            "target and eviction classification");
                    extraction_layers(record, kind, terminated);
                }
            }
        }
        return;
    }
    if (name == "POLICY_ENDPOINTS") {
        const std::uint64_t lower[]{1, 1, 1, 1, 1, 2352, 1, 1, 1, 2};
        const std::uint64_t upper[]{65536, 1024, 8, 3600000, 30000, 33554432, 1176, 4096, 4, 8};
        for (int field = 0; field < 10; ++field) {
            for (auto value : {lower[field] - 1, lower[field], upper[field], upper[field] + 1}) {
                ExtractionPolicy policy;
                if (field == 3) {
                    policy.local_recovery_time_ms = 1;
                }
                set_policy_field(policy, field, value);
                require(policy.validate() == (value < lower[field] || value > upper[field]
                                                  ? ReadError::InvalidPolicy
                                                  : ReadError::None),
                        "both inclusive policy endpoints and adjacent invalid values");
            }
        }
        ExtractionPolicy policy;
        policy.total_time_ms = 10;
        policy.local_recovery_time_ms = 11;
        require(policy.validate() == ReadError::InvalidPolicy, "local deadline bounded by total");
        return;
    }
    if (name == "INVALIDATION") {
        for (bool deadline : {false, true}) {
            for (int failure = 0; failure < 7; ++failure) {
                VirtualClock clock;
                Cancellation cancel;
                SharedBudget budget({}, clock);
                ReadSession session(identity, {{10}, {50}}, budget, cancel);
                ReviewBackend backend(clock, cancel);
                if (failure < 3) {
                    const ReadError causes[]{ReadError::Removed, ReadError::NoMedia,
                                             ReadError::UnitAttention};
                    backend.cause = causes[failure];
                } else {
                    backend.changed_identity = failure - 2;
                }
                backend.late_cancel = !deadline;
                backend.late_deadline = deadline;
                auto result = session.read_once(backend, block);
                require(result.error == (deadline ? ReadError::Deadline : ReadError::Cancelled),
                        "outward termination precedence unchanged");
                require(result.pcm.capacity() == 0 && budget.memory_used().value == 0,
                        "terminated PCM destroyed and charge released");
                invalidation_diagnostics(result, backend.cause, backend.changed_identity);
                clock.time = 0;
                require(session.read_once(backend, block).error == ReadError::StaleIdentity,
                        "invalidation survives simultaneous deadline or cancellation");
                require(backend.calls == 1, "invalidated session never dispatches again");
            }
        }
    } else if (name == "EXCEPTIONS") {
        for (int kind : {1, 2}) {
            VirtualClock clock;
            Cancellation cancel;
            SharedBudget budget({}, clock);
            ReadSession session(identity, {{10}, {50}}, budget, cancel);
            ReviewBackend backend(clock, cancel);
            require(budget.consume_read(cancel) == ReadError::None, "prior charged read");
            backend.exception = kind;
            auto result = session.read_once(backend, block, 7, 9);
            require(result.observation.sequence == 2 && result.observation.pass == 7 &&
                        result.observation.cache_epoch == 9 && budget.reads() == 2,
                    "postdispatch exception retains charged request sequence");
            require(result.error == (kind == 2 ? ReadError::MemoryLimit : ReadError::Protocol),
                    "unexpected backend exception is contract violation, not transport error");
            require(budget.memory_used().value == 0, "exception releases reservation");
            exception_diagnostics(result, kind);
        }
    } else if (name == "DIAGNOSTICS") {
        for (bool deadline : {false, true}) {
            VirtualClock clock;
            Cancellation cancel;
            SharedBudget budget({}, clock);
            ReadSession session(identity, {{10}, {50}}, budget, cancel);
            ReviewBackend backend(clock, cancel);
            require(budget.consume_read(cancel) == ReadError::None, "prior read");
            backend.cause = ReadError::Medium;
            backend.late_deadline = deadline;
            backend.malformed = deadline ? 0 : 4;
            auto result = session.read_once(backend, block, 7, 9);
            require(result.error == (deadline ? ReadError::Deadline : ReadError::MalformedResponse),
                    "termination or postcondition wins outward status");
            diagnostics(result, ReadError::Medium,
                        deadline ? ReadError::None : ReadError::MalformedResponse);
        }
    } else if (name == "COORDINATES") {
        const auto end = std::numeric_limits<std::int64_t>::max() / 588;
        // MAX = end*588 + 343; the last frame is end*588 - 1.
        require(generate_pcm({{end - 1}, {end}}, 17, Wave::Periodic, 344).size() == 2352,
                "largest positive offset at exact maximum range accepted");
        bool rejected = false;
        try {
            (void)generate_pcm({{end - 1}, {end}}, 17, Wave::Periodic, 345);
        } catch (const std::invalid_argument &) {
            rejected = true;
        }
        require(rejected, "last frame plus offset overflow rejected before signed addition");
        require(generate_pcm({{end - 1}, {end}}, 17, Wave::Periodic, -1176).size() == 2352,
                "largest negative allowed offset remains representable");
        require(generate_pcm({{0}, {1}}, 17, Wave::Periodic, -1176).size() == 2352,
                "negative synthetic coordinates explicitly legal");
        for (auto offset : {-1177, 1177}) {
            rejected = false;
            try {
                (void)generate_pcm({{0}, {1}}, 17, Wave::Periodic, offset);
            } catch (const std::invalid_argument &) {
                rejected = true;
            }
            require(rejected, "both offset policy endpoints rejected outside bound");
        }
    } else if (name == "MALFORMED") {
        for (int field = 1; field <= 6; ++field) {
            VirtualClock clock;
            Cancellation cancel;
            SharedBudget budget({}, clock);
            ReadSession session(identity, {{10}, {50}}, budget, cancel);
            ReviewBackend backend(clock, cancel);
            backend.malformed = field;
            auto result = session.read_once(backend, block, 7, 9);
            require(result.error == ReadError::MalformedResponse && result.pcm.capacity() == 0 &&
                        budget.memory_used().value == 0,
                    "all malformed metadata/allocation rejected");
        }
    } else if (name == "LEDGER") {
        VirtualClock clock;
        Cancellation cancel;
        SharedBudget budget({}, clock);
        require(budget.reserve({2352}), "reservation accepted");
        budget.release({2353});
        require(budget.status(cancel) == ReadError::MemoryLimit && !budget.reserve({1}) &&
                    budget.memory_used().value == 2352,
                "overrelease poisons instead of forgiving");
        EpochLedger ledger(identity);
        CacheEvaluation evaluation{identity};
        evaluation.state = CacheState::EvaluatedNonCaching;
        evaluation.method_key = 1;
        require(!ledger.establish(evaluation, false, {0}),
                "noncaching failed observation rejected");
        require(ledger.establish(evaluation, true, {0}) && ledger.epoch() == 1 &&
                    ledger.evidence() == IndependenceEvidence::EvaluatedNonCaching,
                "noncaching completed observation advances epoch");
        for (int key = 0; key < 4; ++key) {
            evaluation.identity = identity;
            if (key == 0) {
                ++evaluation.identity.device_key;
            }
            if (key == 1) {
                ++evaluation.identity.firmware_key;
            }
            if (key == 2) {
                ++evaluation.identity.bridge_key;
            }
            if (key == 3) {
                ++evaluation.identity.media_generation;
            }
            require(!ledger.establish(evaluation, true, {0}) && ledger.epoch() == 1,
                    "all evaluation identity keys bound");
        }
    } else if (name == "FRAME_MAPPING") {
        VirtualClock clock;
        Cancellation cancel;
        const auto truth = generate_pcm(block, 17);
        ReadRequest request{block, identity, {3600000}, {4704}, 1, 0, 0};
        for (auto fault : {Fault::DropFrame, Fault::RepeatFrame}) {
            SimulatedBackend backend(clock);
            backend.fault = fault;
            auto result = backend.read_once(request, cancel);
            require(std::equal(truth.begin(), truth.begin() + 32, result.pcm.begin()),
                    "prefix before missing/repeated frame unchanged");
            for (std::size_t i = 32; i < truth.size(); ++i) {
                const auto source = fault == Fault::DropFrame ? (i + 4 < truth.size() ? i + 4 : i)
                                                              : (i < 36 ? i : i - 4);
                require(result.pcm[i] == truth[source], "exact missing/repeated frame mapping");
            }
        }
    } else {
        throw std::runtime_error("unknown review test");
    }
}
int main(int argc, char **argv) {
    try {
        require(argc == 2, "named review test required");
        run(argv[1]);
        std::cout << "PASS " << argv[1] << '\n';
        return 0;
    } catch (const std::exception &error) {
        std::cerr << "FAIL " << (argc > 1 ? argv[1] : "arguments") << ": " << error.what() << '\n';
        return 1;
    }
}
