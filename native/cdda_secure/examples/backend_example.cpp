// SPDX-License-Identifier: Apache-2.0
#include "open2352/session.hpp"
#include <chrono>
#include <iostream>
#include <vector>

class Clock final : public open2352::MonotonicClock {
  public:
    std::int64_t now_ms() const noexcept override {
        return std::chrono::duration_cast<std::chrono::milliseconds>(
                   std::chrono::steady_clock::now().time_since_epoch())
            .count();
    }
};
// Synthetic successful downstream backend, not a physical-device implementation.
// A real adapter must enforce deadline/cap before I/O and expose device failures.
class Backend final : public open2352::ReadBackend {
  public:
    open2352::SectorCount maximum_sectors() const noexcept override {
        return {24};
    }
    open2352::ReadResponse read_once(const open2352::ReadRequest &request,
                                     const open2352::Cancellation &cancellation) override {
        open2352::ReadResponse response;
        response.observation = {request.range, request.identity,    request.sequence,
                                request.pass,  request.cache_epoch, 0};
        if (cancellation.requested()) {
            response.error = open2352::ReadError::Cancelled;
            return response;
        }
        const auto bytes = open2352::pcm_bytes(request.range);
        if (!bytes || bytes->value > request.maximum_response_bytes.value) {
            response.error = open2352::ReadError::InvalidRange;
            return response;
        }
        response.pcm.resize(static_cast<std::size_t>(bytes->value));
        for (std::size_t frame = 0; frame < response.pcm.size(); frame += 4) {
            open2352::encode_stereo_frame(response.pcm.data() + frame, -32768, 0x1234);
        }
        return response;
    }
};
int main() {
    // Clock and cancellation outlive budget/session. Backend is borrowed only
    // while synchronous read_once executes, all on one exclusive worker.
    Clock clock;
    open2352::Cancellation cancellation;
    open2352::SharedBudget budget({}, clock);
    open2352::ReadSession session({1, 1, 1, 1}, {{0}, {10}}, budget, cancellation);
    Backend backend;
    auto response = session.read_once(backend, {{0}, {1}});
    if (response.error != open2352::ReadError::None || response.pcm.size() != 2352 ||
        response.memory_charge.value != 2352 || budget.memory_used().value != 2352) {
        return 1;
    }
    std::cout << "ReadOnly: live PCM charge = " << budget.memory_used().value << " bytes\n";
    // Consume PCM here. This remains a single unverified observation.
    const auto charge = response.memory_charge;
    std::vector<std::uint8_t>().swap(response.pcm);
    // Manual accounting: destroy storage first, then release exactly once.
    budget.release(charge);
    response.memory_charge = {0};
    std::cout << "After buffer destruction/release = " << budget.memory_used().value << " bytes\n";
    return budget.memory_used().value == 0 ? 0 : 1;
}
