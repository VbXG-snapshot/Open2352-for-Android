// SPDX-License-Identifier: Apache-2.0
#pragma once
#include "policy.hpp"
#include <array>
namespace open2352 {
// Fixed-capacity complete-sector candidates. The owning scheduler must reserve
// sizeof(SectorConsensus) before allocation. Epoch zero contributes no vote.
class SectorConsensus {
  public:
    struct Support {
        std::array<std::uint32_t, 4> observations{}, epochs{};
        std::uint32_t count{0}, selected{0};
        bool accepted{false};
    };
    Support support(PublicationPolicy policy) const noexcept {
        Support value;
        value.count = count_;
        value.selected = leading(policy);
        value.accepted = accepted(policy);
        for (std::uint32_t i = 0; i < count_; ++i) {
            value.observations[i] = candidates_[i].observation_votes;
            value.epochs[i] = candidates_[i].votes;
        }
        return value;
    }
    void observe(const std::uint8_t *sector, std::uint64_t epoch,
                 std::uint32_t maximum_candidates = 4) noexcept;
    // Trusted successful target response ID; zero, probe responses and duplicate
    // slices must not vote. Qualified epoch is separately deduplicated.
    void observe_observation(const std::uint8_t *sector, std::uint64_t observation_sequence,
                             std::uint64_t qualified_epoch,
                             std::uint32_t maximum_candidates = 4) noexcept;
    bool accepted(PublicationPolicy policy) const noexcept;
    const std::array<std::uint8_t, bytes_per_sector> &
    winner(PublicationPolicy policy) const noexcept;
    bool accepted() const noexcept;
    bool conflicted() const noexcept {
        return count_ > 1 || unstable_;
    }
    bool unstable() const noexcept {
        return unstable_;
    }
    const std::array<std::uint8_t, bytes_per_sector> &winner() const noexcept;

  private:
    struct Candidate {
        std::array<std::uint8_t, bytes_per_sector> pcm{};
        std::uint32_t votes{0};
        std::uint32_t observation_votes{0};
    };
    std::array<Candidate, 4> candidates_{};
    std::array<std::uint64_t, 8> epochs_{};
    std::uint32_t count_{0};
    std::uint32_t epoch_count_{0};
    bool unstable_{false};
    std::array<std::uint64_t, 8> observations_{};
    std::uint32_t observation_count_{0};
    std::uint32_t
    leading(PublicationPolicy policy = PublicationPolicy::RequireQualifiedCache) const noexcept;
};
} // namespace open2352
