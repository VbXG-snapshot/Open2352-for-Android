// SPDX-License-Identifier: Apache-2.0
#include "simulated_backend.hpp"
#include <algorithm>
#include <limits>
#include <stdexcept>

namespace test_support {
// Independent truth generator writes bytes directly, not via production encoder.
// Stateless integer mixing: PCM depends on absolute frame and seed, not layout.
std::vector<std::uint8_t> generate_pcm(AudioRange range, std::uint32_t seed, Wave wave,
                                       std::int64_t frame_offset) {
    if (range.begin.value < 0 || range.end.value <= range.begin.value ||
        range.end.value > std::numeric_limits<std::int64_t>::max() / 588 ||
        range.end.value - range.begin.value > 4096 || frame_offset < -1176 || frame_offset > 1176) {
        throw std::invalid_argument("bounded test PCM range required");
    }
    const auto first_frame = range.begin.value * 588;
    const auto last_frame = range.end.value * 588 - 1;
    // Check both final coordinates before signed addition. Negative synthetic frame
    // coordinates are legal; LBA remains nonnegative and offsets stay bounded.
    if ((frame_offset > 0 &&
         last_frame > std::numeric_limits<std::int64_t>::max() - frame_offset) ||
        (frame_offset < 0 &&
         first_frame < std::numeric_limits<std::int64_t>::min() - frame_offset)) {
        throw std::invalid_argument("test PCM frame coordinate overflow");
    }
    const auto count = static_cast<std::size_t>(range.end.value - range.begin.value) * 588;
    std::vector<std::uint8_t> output(count * 4);
    for (std::size_t index = 0; index < count; ++index) {
        const auto position =
            range.begin.value * 588 + static_cast<std::int64_t>(index) + frame_offset;
        std::uint64_t value = 0;
        if (wave == Wave::Periodic) {
            value = static_cast<std::uint64_t>(position) % 8 * 0x01020304ULL;
        } else if (wave == Wave::Deterministic) {
            value = static_cast<std::uint64_t>(position) + seed * 0x9e3779b9ULL;
            value = (value ^ (value >> 30)) * 0xbf58476d1ce4e5b9ULL;
            value = (value ^ (value >> 27)) * 0x94d049bb133111ebULL;
            value ^= value >> 31;
        }
        for (std::size_t byte = 0; byte < 4; ++byte) {
            output[index * 4 + byte] = static_cast<std::uint8_t>(value >> (byte * 8));
        }
    }
    return output;
}
ReadResponse SimulatedBackend::read_once(const ReadRequest &request,
                                         const Cancellation &cancellation) {
    ++calls;
    requests.push_back(request);
    clock.time += elapsed_per_read;
    if (cancel_at_call == calls && cancel_signal)
        cancel_signal->cancel();
    if (terminal_at_call == calls)
        fault = Fault::Removal;
    ReadResponse response;
    response.observation = {request.range, request.identity,    request.sequence,
                            request.pass,  request.cache_epoch, 1};
    if (stale) {
        ++response.observation.identity.media_generation;
    }
    if (cancellation.requested()) {
        response.error = ReadError::Cancelled;
        return response;
    }
    const auto active_fault =
        short_from_lba >= 0 && request.range.begin.value >= short_from_lba ? Fault::Short
        : fail_above_sectors != 0 &&
                request.range.end.value - request.range.begin.value <= fail_above_sectors
            ? Fault::None
            : fault;
    switch (active_fault) {
    case Fault::Timeout:
        response.error = ReadError::Timeout;
        break;
    case Fault::Transport:
        response.error = ReadError::Transport;
        break;
    case Fault::Protocol:
        response.error = ReadError::Protocol;
        break;
    case Fault::Medium:
        response.error = ReadError::Medium;
        break;
    case Fault::UnitAttention:
        response.error = ReadError::UnitAttention;
        break;
    case Fault::NoAudio:
        response.error = ReadError::NoAudio;
        break;
    case Fault::NoMedia:
        response.error = ReadError::NoMedia;
        break;
    case Fault::Removal:
        response.error = ReadError::Removed;
        break;
    default:
        break;
    }
    if (response.error != ReadError::None) {
        return response;
    }
    const auto size =
        static_cast<std::uint64_t>(request.range.end.value - request.range.begin.value) * 2352;
    if (size > request.maximum_response_bytes.value) {
        response.error = ReadError::MemoryLimit;
        return response;
    }
    std::int64_t shift = 0;
    if (fault == Fault::FixedOffset) {
        shift = offset;
    } else if (fault == Fault::RandomOffset) {
        shift = static_cast<std::int64_t>((seed * 1103515245ULL + calls * 12345ULL) % 2353) - 1176;
        if (shift == 0) {
            shift = 1;
        }
    }
    if (alternating_offset)
        shift = calls == 1 ? 0 : offset;
    response.pcm = generate_pcm(request.range, seed, wave, shift);
    if (fault == Fault::PersistentFlip || fault == Fault::CacheHiding ||
        (fault == Fault::FlipOnce && calls == 1)) {
        response.pcm.at(flip_byte) ^= 0x40;
    }
    if (many_flips_once && calls == 1) {
        for (std::size_t sector = 4; sector < 20; ++sector)
            response.pcm.at(sector * bytes_per_sector + 8) ^= 0x40;
    }
    if (adjacent_flips_once && calls == 1) {
        response.pcm.at(6 * bytes_per_sector + 8) ^= 0x40;
        response.pcm.at(7 * bytes_per_sector + 9) ^= 0x80;
    }
    if (multiple_flips_once && calls == 1) {
        response.pcm.at(6 * bytes_per_sector + 8) ^= 0x40;
        response.pcm.at(14 * bytes_per_sector + 9) ^= 0x80;
    }
    if (fault == Fault::CacheHiding) {
        if (cached.empty()) {
            cached = response.pcm;
        }
        response.pcm = cached;
    }
    if (fault == Fault::DropFrame) {
        for (std::size_t index = 32; index + 4 < response.pcm.size(); ++index) {
            response.pcm[index] = response.pcm[index + 4];
        }
    } else if (fault == Fault::RepeatFrame) {
        for (std::size_t index = response.pcm.size(); index-- > 36;) {
            response.pcm[index] = response.pcm[index - 4];
        }
    } else if (active_fault == Fault::Short) {
        response.pcm.resize(response.pcm.size() - 4);
    } else if (fault == Fault::Cancel && cancel_signal) {
        cancel_signal->cancel();
    } else if (fault == Fault::Deadline) {
        clock.time = request.deadline.milliseconds;
    }
    return response;
}
} // namespace test_support
