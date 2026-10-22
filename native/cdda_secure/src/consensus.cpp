// SPDX-License-Identifier: Apache-2.0
#include "open2352/consensus.hpp"
#include <algorithm>
namespace open2352 {
void SectorConsensus::observe_observation(const std::uint8_t *sector, std::uint64_t sequence,
                                          std::uint64_t epoch,
                                          std::uint32_t maximum_candidates) noexcept {
    if (sequence == 0 ||
        std::find(observations_.begin(), observations_.begin() + observation_count_, sequence) !=
            observations_.begin() + observation_count_)
        return;
    if (observation_count_ == observations_.size()) {
        unstable_ = true;
        return;
    }
    observations_[observation_count_++] = sequence;
    observe(sector, epoch, maximum_candidates);
    if (unstable_)
        return;
    for (std::uint32_t i = 0; i < count_; ++i) {
        if (std::equal(candidates_[i].pcm.begin(), candidates_[i].pcm.end(), sector)) {
            ++candidates_[i].observation_votes;
            return;
        }
    }
}
const std::array<std::uint8_t, bytes_per_sector> &
SectorConsensus::winner(PublicationPolicy policy) const noexcept {
    return candidates_[leading(policy)].pcm;
}
void SectorConsensus::observe(const std::uint8_t *sector, std::uint64_t epoch,
                              std::uint32_t maximum_candidates) noexcept {
    std::uint32_t index = 0;
    while (index < count_ &&
           !std::equal(candidates_[index].pcm.begin(), candidates_[index].pcm.end(), sector)) {
        ++index;
    }
    if (index == count_) {
        if (maximum_candidates == 0 || maximum_candidates > candidates_.size() ||
            count_ >= maximum_candidates) {
            unstable_ = true;
            return;
        }
        std::copy_n(sector, bytes_per_sector, candidates_[count_++].pcm.begin());
    }
    if (epoch == 0 || std::find(epochs_.begin(), epochs_.begin() + epoch_count_, epoch) !=
                          epochs_.begin() + epoch_count_) {
        return;
    }
    if (epoch_count_ == epochs_.size()) {
        unstable_ = true;
        return;
    }
    epochs_[epoch_count_++] = epoch;
    ++candidates_[index].votes;
}
std::uint32_t SectorConsensus::leading(PublicationPolicy policy) const noexcept {
    const auto votes = [policy](const Candidate &c) {
        return policy == PublicationPolicy::AllowLocalConsistency ? c.observation_votes : c.votes;
    };
    std::uint32_t index = 0;
    for (std::uint32_t other = 1; other < count_; ++other) {
        if (votes(candidates_[other]) > votes(candidates_[index])) {
            index = other;
        }
    }
    return index;
}
bool SectorConsensus::accepted() const noexcept {
    return accepted(PublicationPolicy::RequireQualifiedCache);
}
bool SectorConsensus::accepted(PublicationPolicy policy) const noexcept {
    const auto votes = [policy](const Candidate &c) {
        return policy == PublicationPolicy::AllowLocalConsistency ? c.observation_votes : c.votes;
    };
    if (unstable_ || count_ == 0) {
        return false;
    }
    const auto leader = leading(policy);
    if (count_ == 1) {
        return votes(candidates_[leader]) >= 2;
    }
    std::uint32_t runner_up = 0;
    for (std::uint32_t other = 0; other < count_; ++other) {
        if (other != leader) {
            runner_up = std::max(runner_up, votes(candidates_[other]));
        }
    }
    return votes(candidates_[leader]) >= 3 && votes(candidates_[leader]) >= runner_up + 2;
}
const std::array<std::uint8_t, bytes_per_sector> &SectorConsensus::winner() const noexcept {
    return candidates_[leading()].pcm;
}
} // namespace open2352
