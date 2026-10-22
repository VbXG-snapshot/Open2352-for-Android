// SPDX-License-Identifier: Apache-2.0
#pragma once
#include <atomic>
#include <cstddef>
#include <cstdint>
#include <optional>
#include <vector>

namespace open2352 {
constexpr std::uint32_t bytes_per_sector = 2352;
constexpr std::uint32_t stereo_frames_per_sector = 588;
constexpr std::uint32_t bytes_per_stereo_frame = 4;
constexpr std::uint32_t pcm_sample_rate_hz = 44100;
struct Lba {
    std::int64_t value;
};
struct SectorCount {
    std::uint32_t value;
};
struct StereoFrameCount {
    std::uint64_t value;
};
struct ByteCount {
    std::uint64_t value;
};
// Nonnegative half-open range; only TOC-confirmed continuous audio is legal.
struct AudioRange {
    Lba begin;
    Lba end;
};
std::optional<ByteCount> pcm_bytes(AudioRange range) noexcept;
std::optional<ByteCount> pcm_bytes(StereoFrameCount frames) noexcept;
bool contains(AudioRange outer, AudioRange inner) noexcept;
void encode_stereo_frame(std::uint8_t *destination, std::int16_t left, std::int16_t right) noexcept;
// Opaque application-provided keys bind firmware and bridge identity. No guessing.
struct DeviceIdentity {
    std::uint64_t device_key;
    std::uint64_t firmware_key;
    std::uint64_t bridge_key;
    std::uint64_t media_generation;
};
bool operator==(const DeviceIdentity &left, const DeviceIdentity &right) noexcept;
bool operator!=(const DeviceIdentity &left, const DeviceIdentity &right) noexcept;
enum class ReadError {
    None,
    InvalidRange,
    InvalidPolicy,
    ShortRead,
    Timeout,
    Transport,
    Protocol,
    Medium,
    UnitAttention,
    NoAudio,
    NoMedia,
    Removed,
    Cancelled,
    Deadline,
    ReadLimit,
    RecoveryLimit,
    MemoryLimit,
    StaleIdentity,
    MalformedResponse
};
// Relative monotonic clock milliseconds; all parties use the same injected clock.
struct MonotonicDeadline {
    std::int64_t milliseconds;
};
class MonotonicClock {
  public:
    virtual ~MonotonicClock() = default;
    virtual std::int64_t now_ms() const noexcept = 0;
};
class Cancellation {
  public:
    void cancel() noexcept {
        requested_.store(true, std::memory_order_relaxed);
    }
    bool requested() const noexcept {
        return requested_.load(std::memory_order_relaxed);
    }

  private:
    std::atomic<bool> requested_{false};
};
struct ReadRequest {
    AudioRange range;
    DeviceIdentity identity;
    MonotonicDeadline deadline;
    ByteCount maximum_response_bytes;
    std::uint64_t sequence;
    std::uint32_t pass;
    std::uint64_t cache_epoch;
};
struct ReadObservation {
    AudioRange requested_range;
    DeviceIdentity identity;
    std::uint64_t sequence;
    std::uint32_t pass;
    std::uint64_t cache_epoch;
    std::uint64_t elapsed_ms;
};
// Numeric backend-defined codes avoid allocation while reporting failures. Zero
// means unavailable; recovery stays backend-owned and consumes its supplied deadline.
struct TransportContext {
    std::int64_t native_code{0};
    bool recovery_attempted{false};
    bool recovery_succeeded{false};
    std::int64_t recovery_code{0};
};
enum class BackendException { None, ContractViolation, AllocationFailure };
struct ReadResponse {
    // Outward status: cancellation/deadline, then postcondition, then backend cause.
    ReadError error{ReadError::None};
    std::vector<std::uint8_t> pcm;
    // Session output is the authoritative charged request (sequence 0 before dispatch).
    ReadObservation observation{};
    ReadError backend_error{ReadError::None};
    ReadError termination_error{ReadError::None};
    ReadError postcondition_error{ReadError::None};
    // Raw returned observation for diagnosis; absent if no backend response exists.
    std::optional<ReadObservation> backend_observation;
    TransportContext transport{};
    BackendException exception{BackendException::None};
    // Successful output keeps this exact reservation until PCM storage is destroyed.
    ByteCount memory_charge{0};
    // Session-assigned successful real response ID, zero on failure. Not command
    // sequence or cache epoch. Slices/callbacks of this response retain this ID.
    std::uint64_t observation_sequence{0};
    // Device dispatch fact, independent of the conservative budget attempt.
    bool dispatched{false};
};
// Borrowed for the exclusive worker lifetime; one command, never hidden retries.
// Return owned 44.1 kHz signed 16-bit stereo little-endian PCM, bounded by request.
// Backend must honor remaining deadline and response allocation cap before allocation.
// Backend owns transport recovery. Cancellation cannot interrupt blocking backend I/O.
// All dependencies and this backend are borrowed through the synchronous call;
// caller provides one exclusive worker (only Cancellation::cancel is cross-thread).
// Return expected failures in error and recovery context in transport. Do not throw
// for device failures: bad_alloc maps to MemoryLimit/AllocationFailure; any other
// exception is Protocol/ContractViolation, never a fabricated transport failure.
// Backend fills observation; session preserves it separately, validates metadata,
// and supplies the authoritative request observation on all postdispatch paths.
enum class SpeedRecoveryStatus { Unsupported, Accepted, Failed };
struct SpeedRecoveryRequest {
    DeviceIdentity identity;
    MonotonicDeadline deadline;
};
struct SpeedRecoveryResponse {
    SpeedRecoveryStatus status{SpeedRecoveryStatus::Unsupported};
    // Requested rate only; never a measured physical speed. Accepted requires
    // a valid backend-known candidate strictly below its current request.
    std::uint32_t requested_kib_per_second{0};
    std::int64_t native_code{0};
};
class ReadBackend {
  public:
    virtual ~ReadBackend() = default;
    virtual SectorCount maximum_sectors() const noexcept = 0;
    // Direct/simulated legacy backends dispatch when invoked. Boundaries that can
    // reject before I/O must explicitly report the latest call, including throws.
    virtual bool last_read_dispatched() const noexcept {
        return true;
    }
    // One explicit control operation, never reads PCM or retries internally.
    // The backend validates a lower candidate against its current request.
    virtual SpeedRecoveryResponse request_lower_speed(const SpeedRecoveryRequest &,
                                                      const Cancellation &) {
        return {};
    }
    virtual ReadResponse read_once(const ReadRequest &request,
                                   const Cancellation &cancellation) = 0;
};
} // namespace open2352
