// SPDX-License-Identifier: Apache-2.0
#pragma once
#include "session.hpp"
namespace open2352 {
// Destroys owned storage before releasing the successful response's exact charge.
void destroy_pcm(ReadResponse &response, SharedBudget &budget) noexcept;
struct CacheRead {
    ReadResponse response;
    std::uint64_t epoch{0};
    IndependenceEvidence evidence{IndependenceEvidence::Unknown};
    std::uint32_t evicted_sectors{0};
};
// Exclusive synchronous worker; all references are borrowed. An evaluated model
// is supplied by the application, not inferred here. Epochs require actual I/O.
class CacheReader {
  public:
    CacheReader(DeviceIdentity identity, AudioRange audio, ReadSession &session,
                SharedBudget &budget, const Cancellation &cancellation,
                const MonotonicClock &clock);
    CacheRead read(ReadBackend &backend, AudioRange guarded_target,
                   const CacheEvaluation &evaluation, std::uint32_t pass,
                   std::optional<MonotonicDeadline> command_deadline = std::nullopt,
                   DiagnosticLog *diagnostics = nullptr);

    // One bounded command outside window +/-32; legal-space shortage is a skip.
    // Successful I/O is diagnostic only: never a target vote or qualified epoch.
    ReadError heuristic_remote(ReadBackend &backend, AudioRange window, std::uint32_t pass,
                               MonotonicDeadline deadline, ExtractionResult &result);

  private:
    const DeviceIdentity identity_;
    const AudioRange audio_;
    ReadSession &session_;
    SharedBudget &budget_;
    // Cancellation is enforced by the borrowed ReadSession on every command.
    [[maybe_unused]] const Cancellation &cancellation_;
    const MonotonicClock &clock_;
    std::uint64_t next_epoch_{0};
};
} // namespace open2352
