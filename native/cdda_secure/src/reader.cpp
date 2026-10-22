// SPDX-License-Identifier: Apache-2.0
#include "open2352/session.hpp"
#include <limits>
#include <new>

namespace open2352 {
bool CacheAssessment::qualified_for(DeviceIdentity expected) const noexcept {
    if (execution != ProbeExecution::Completed || termination != ReadError::None ||
        method_version == 0 || identity != expected || !qualification ||
        qualification->identity != expected || expected.device_key == 0 ||
        expected.firmware_key == 0 || expected.bridge_key == 0 || expected.media_generation == 0 ||
        qualification->method_key == 0)
        return false;
    const auto &q = *qualification;
    if (q.state == CacheState::EvaluatedNonCaching)
        return q.cache_bound.value == 0 && q.prefetch_bound.value == 0;
    return q.state == CacheState::EvaluatedEviction && q.cache_bound.value > 0 &&
           static_cast<std::uint64_t>(q.cache_bound.value) + q.prefetch_bound.value + 32 <= 4096;
}
std::optional<ByteCount> pcm_bytes(AudioRange range) noexcept {
    if (range.begin.value < 0 || range.end.value <= range.begin.value) {
        return std::nullopt;
    }
    const auto sectors = static_cast<std::uint64_t>(range.end.value - range.begin.value);
    if (sectors > std::numeric_limits<std::uint64_t>::max() / bytes_per_sector) {
        return std::nullopt;
    }
    return ByteCount{sectors * bytes_per_sector};
}
std::optional<ByteCount> pcm_bytes(StereoFrameCount frames) noexcept {
    if (frames.value > std::numeric_limits<std::uint64_t>::max() / bytes_per_stereo_frame) {
        return std::nullopt;
    }
    return ByteCount{frames.value * bytes_per_stereo_frame};
}
bool contains(AudioRange outer, AudioRange inner) noexcept {
    return pcm_bytes(outer).has_value() && pcm_bytes(inner).has_value() &&
           inner.begin.value >= outer.begin.value && inner.end.value <= outer.end.value;
}
void encode_stereo_frame(std::uint8_t *destination, std::int16_t left,
                         std::int16_t right) noexcept {
    const auto left_bits = static_cast<std::uint16_t>(left);
    const auto right_bits = static_cast<std::uint16_t>(right);
    destination[0] = static_cast<std::uint8_t>(left_bits);
    destination[1] = static_cast<std::uint8_t>(left_bits >> 8);
    destination[2] = static_cast<std::uint8_t>(right_bits);
    destination[3] = static_cast<std::uint8_t>(right_bits >> 8);
}
bool operator==(const DeviceIdentity &left, const DeviceIdentity &right) noexcept {
    return left.device_key == right.device_key && left.firmware_key == right.firmware_key &&
           left.bridge_key == right.bridge_key && left.media_generation == right.media_generation;
}
bool operator!=(const DeviceIdentity &left, const DeviceIdentity &right) noexcept {
    return !(left == right);
}
ReadSession::ReadSession(DeviceIdentity identity, AudioRange audio, SharedBudget &budget,
                         const Cancellation &cancellation)
    : identity_(identity), audio_(audio), budget_(budget), cancellation_(cancellation) {}
ReadResponse ReadSession::read_once(ReadBackend &backend, AudioRange range, std::uint32_t pass,
                                    std::uint64_t cache_epoch,
                                    std::optional<MonotonicDeadline> command_deadline) {
    ReadResponse failure;
    failure.observation = {range, identity_, 0, pass, cache_epoch, 0};
    if (invalidated_) {
        failure.error = ReadError::StaleIdentity;
        return failure;
    }
    const auto bytes = pcm_bytes(range);
    if (!bytes || !contains(audio_, range) ||
        static_cast<std::uint64_t>(range.end.value - range.begin.value) >
            backend.maximum_sectors().value ||
        bytes->value > std::numeric_limits<std::size_t>::max()) {
        failure.error = ReadError::InvalidRange;
        return failure;
    }
    failure.error = budget_.status(cancellation_);
    if (failure.error != ReadError::None) {
        return failure;
    }
    const auto now =
        budget_.deadline().milliseconds - static_cast<std::int64_t>(budget_.remaining_ms());
    if (command_deadline && command_deadline->milliseconds <= now) {
        failure.error = ReadError::Deadline;
        return failure;
    }
    if (!budget_.reserve(*bytes)) {
        failure.error = ReadError::MemoryLimit;
        return failure;
    }
    failure.error = budget_.consume_read(cancellation_);
    if (failure.error != ReadError::None) {
        budget_.release(*bytes);
        return failure;
    }
    auto deadline = budget_.deadline();
    if (command_deadline && command_deadline->milliseconds < deadline.milliseconds) {
        deadline = *command_deadline;
    }
    const ReadRequest request{range,           identity_, deadline,   *bytes,
                              budget_.reads(), pass,      cache_epoch};
    ReadResponse response;
    try {
        response = backend.read_once(request, cancellation_);
        response.backend_error = response.error;
        response.backend_observation = response.observation;
        response.exception = BackendException::None;
        response.postcondition_error = ReadError::None;
        if (response.observation.identity != identity_) {
            response.postcondition_error = ReadError::StaleIdentity;
        } else if (response.observation.requested_range.begin.value != range.begin.value ||
                   response.observation.requested_range.end.value != range.end.value ||
                   response.observation.sequence != request.sequence ||
                   response.observation.pass != pass ||
                   response.observation.cache_epoch != cache_epoch ||
                   response.pcm.capacity() > bytes->value) {
            response.postcondition_error = ReadError::MalformedResponse;
        } else if (response.backend_error == ReadError::None &&
                   response.pcm.size() != bytes->value) {
            response.postcondition_error = ReadError::ShortRead;
        }
        // Media/identity invalidation is independent of outward termination precedence.
        // Even an unusable or late response can invalidate all future observations.
        if (response.postcondition_error == ReadError::StaleIdentity ||
            response.backend_error == ReadError::StaleIdentity ||
            response.backend_error == ReadError::UnitAttention ||
            response.backend_error == ReadError::NoMedia ||
            response.backend_error == ReadError::Removed) {
            invalidated_ = true;
        }
    } catch (const std::bad_alloc &) {
        response.postcondition_error = ReadError::MemoryLimit;
        response.exception = BackendException::AllocationFailure;
    } catch (...) {
        response.postcondition_error = ReadError::Protocol;
        response.exception = BackendException::ContractViolation;
    }
    response.dispatched = backend.last_read_dispatched();
    const auto elapsed =
        response.backend_observation ? response.backend_observation->elapsed_ms : 0;
    response.observation = {range, identity_, request.sequence, pass, cache_epoch, elapsed};
    response.termination_error = budget_.status(cancellation_);
    const auto returned_at =
        budget_.deadline().milliseconds - static_cast<std::int64_t>(budget_.remaining_ms());
    if (response.termination_error == ReadError::None && returned_at >= deadline.milliseconds) {
        response.termination_error = ReadError::Deadline;
    }
    response.error =
        response.termination_error != ReadError::None
            ? response.termination_error
            : (response.postcondition_error != ReadError::None ? response.postcondition_error
                                                               : response.backend_error);
    response.memory_charge = {0};
    response.observation_sequence = 0; // never trust a backend-assigned vote ID
    if (response.error != ReadError::None) {
        // Destroy storage before releasing its reservation, including exception paths.
        std::vector<std::uint8_t>().swap(response.pcm);
        budget_.release(*bytes);
    } else {
        response.memory_charge = *bytes;
        response.observation_sequence = ++successful_observations_;
    }
    return response;
}
bool EpochLedger::establish(const CacheEvaluation &evaluation, bool completed,
                            SectorCount legal_nonoverlapping_audio_sectors) noexcept {
    if (!completed || evaluation.identity != identity_ || evaluation.method_key == 0 ||
        epoch_ == std::numeric_limits<std::uint64_t>::max()) {
        return false;
    }
    IndependenceEvidence evidence;
    if (evaluation.state == CacheState::EvaluatedNonCaching) {
        evidence = IndependenceEvidence::EvaluatedNonCaching;
    } else if (evaluation.state == CacheState::EvaluatedEviction) {
        const auto required = static_cast<std::uint64_t>(evaluation.cache_bound.value) +
                              evaluation.prefetch_bound.value + 32;
        if (evaluation.cache_bound.value == 0 || required > 4096 ||
            legal_nonoverlapping_audio_sectors.value < required ||
            legal_nonoverlapping_audio_sectors.value > 4096) {
            return false;
        }
        evidence = IndependenceEvidence::EvaluatedEviction;
    } else {
        return false;
    }
    evidence_ = evidence;
    ++epoch_;
    return true;
}
} // namespace open2352
