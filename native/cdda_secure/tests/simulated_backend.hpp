// SPDX-License-Identifier: Apache-2.0
#pragma once
#include "open2352/session.hpp"
#include <string>

namespace test_support {
using namespace open2352;
struct VirtualClock final : MonotonicClock {
    std::int64_t time{0};
    std::int64_t now_ms() const noexcept override {
        return time;
    }
};
enum class Wave { Deterministic, Silence, Periodic };
enum class Fault {
    None,
    FlipOnce,
    PersistentFlip,
    CacheHiding,
    FixedOffset,
    RandomOffset,
    DropFrame,
    RepeatFrame,
    Short,
    Timeout,
    Transport,
    Protocol,
    Medium,
    UnitAttention,
    NoAudio,
    NoMedia,
    Removal,
    Cancel,
    Deadline
};
std::vector<std::uint8_t> generate_pcm(AudioRange range, std::uint32_t seed,
                                       Wave wave = Wave::Deterministic,
                                       std::int64_t frame_offset = 0);
class SimulatedBackend final : public ReadBackend {
  public:
    explicit SimulatedBackend(VirtualClock &clock) : clock(clock) {}
    SectorCount maximum_sectors() const noexcept override {
        return {sector_cap};
    }
    ReadResponse read_once(const ReadRequest &request, const Cancellation &cancellation) override;
    VirtualClock &clock;
    Fault fault{Fault::None};
    Wave wave{Wave::Deterministic};
    std::uint32_t seed{17};
    std::int64_t offset{1};
    std::size_t flip_byte{8};
    std::uint32_t fail_above_sectors{0};
    std::uint32_t calls{0};
    std::uint32_t sector_cap{24};
    std::vector<ReadRequest> requests;
    bool alternating_offset{false};
    bool multiple_flips_once{false};
    bool adjacent_flips_once{false};
    bool many_flips_once{false};
    std::int64_t elapsed_per_read{0};
    std::uint32_t terminal_at_call{0};
    std::uint32_t cancel_at_call{0};
    std::int64_t short_from_lba{-1};
    Cancellation *cancel_signal{nullptr};
    bool stale{false};
    std::vector<std::uint8_t> cached;
};
} // namespace test_support
