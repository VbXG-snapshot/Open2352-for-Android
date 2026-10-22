// SPDX-License-Identifier: Apache-2.0
#include "open2352/consensus.hpp"
#include <iostream>
#include <stdexcept>
using namespace open2352;
int main() {
    try {
        SectorConsensus consensus;
        std::array<std::uint8_t, bytes_per_sector> a{}, b{};
        b[7] = 1;
        consensus.observe(a.data(), 1);
        consensus.observe(a.data(), 1);
        if (consensus.accepted())
            throw std::runtime_error("same epoch counted twice");
        consensus.observe(b.data(), 2);
        consensus.observe(a.data(), 3);
        if (consensus.accepted())
            throw std::runtime_error("2:1 falsely accepted");
        consensus.observe(a.data(), 4);
        if (!consensus.accepted() || consensus.winner()[7] != 0)
            throw std::runtime_error("3:1 not accepted");
        consensus.observe(b.data(), 5);
        if (consensus.accepted())
            throw std::runtime_error("3:2 falsely accepted");
        for (std::uint64_t epoch = 6; epoch < 9; ++epoch) {
            b[7] = static_cast<std::uint8_t>(epoch);
            consensus.observe(b.data(), epoch);
        }
        if (!consensus.unstable() || consensus.accepted())
            throw std::runtime_error("fifth candidate discarded");
        SectorConsensus limited;
        limited.observe(a.data(), 1, 1);
        limited.observe(b.data(), 2, 1);
        if (!limited.unstable())
            throw std::runtime_error("configured candidate cap ignored");
        SectorConsensus observed;
        observed.observe_observation(a.data(), 1, 0);
        observed.observe_observation(a.data(), 1, 7); // duplicate response cannot add either vote
        observed.observe_observation(b.data(), 2, 8);
        observed.observe_observation(a.data(), 3, 9);
        observed.observe_observation(a.data(), 4, 9); // same qualified epoch, distinct observation
        const auto support = observed.support(PublicationPolicy::AllowLocalConsistency);
        if (support.count != 2 || support.selected != 0 || !support.accepted ||
            support.observations[0] != 3 || support.epochs[0] != 1 ||
            support.observations[1] != 1 || support.epochs[1] != 1)
            throw std::runtime_error("candidate diagnostic did not preserve actual deduplicated dual support");
        const auto strict = observed.support(PublicationPolicy::RequireQualifiedCache);
        if (strict.accepted)
            throw std::runtime_error("diagnostic selected local candidate as strict acceptance");
        std::cout << "PASS consensus\n";
        return 0;
    } catch (const std::exception &error) {
        std::cerr << "FAIL " << error.what() << '\n';
        return 1;
    }
}
