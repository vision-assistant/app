#pragma once

#include <cstdint>
#include <map>
#include <string>
#include <vector>

namespace va_native {

/** SentencePiece / BPE JSON & TSV vocabulary loader and UTF-8 token decoder for Moonshine STT. */
class MoonshineTokenizer {
public:
    void load(const std::string& sttDir);
    bool empty() const noexcept { return vocab_.empty(); }
    const std::vector<int64_t>& domainBiasTokens() const noexcept { return domainBiasTokens_; }
    std::string detokenize(const std::vector<int64_t>& tokens, int64_t bosId, int64_t eosId) const;

private:
    void populateBiasTokens();

    std::map<int64_t, std::string> vocab_;
    std::vector<int64_t> domainBiasTokens_;
    std::string loadedVocabDir_;
};

int64_t selectNextMoonshineToken(
    std::vector<float>& logits,
    const std::vector<int64_t>& genTokens,
    const std::vector<int64_t>& domainBiasTokens,
    int64_t bosId,
    double& outStepLogProb
);

}  // namespace va_native
