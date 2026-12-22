
#include "execution/ort_graph_executor.h"
#include "execution/qnn_graph_executor.h"
#include "vision/vnd_banknote_fusion.h"
#include "image/vision_prep.h"
#include <cassert>
#include <cmath>
#include <cstdlib>
#include <fstream>
#include <iostream>
#include <numeric>

namespace va_native {
// This host executable must never reach a Qualcomm branch.
QnnGraphExecutor::~QnnGraphExecutor() = default;
bool QnnGraphExecutor::ensureLoaded(const std::string&, const std::string&, const std::string&,
                                    const std::string&) { std::abort(); }
bool QnnGraphExecutor::getGraphIoMeta(const std::string&, QnnGraphIoMeta&) const { std::abort(); }
bool QnnGraphExecutor::infer(const std::string&, const float* const*, const size_t*, size_t,
                             std::vector<std::vector<float>>&) { std::abort(); }
}

int main(int argc, char** argv) {
    if (argc != 8) return 11;
    const int classes = std::stoi(argv[7]);
    using namespace va_native;
    QnnGraphExecutor qnn;
    OrtGraphExecutor ort;
    YoloDetector yolo;
    VndBanknoteFusion fusion;
    std::string id;
    int w, h;
    std::cout.precision(9);
    while (std::cin >> id >> w >> h) {
        assert(w > 0 && h > 0 && w <= 4096 && h <= 4096);
        std::vector<uint8_t> rgb(3 * w * h);
        std::ifstream input(id + ".rgb", std::ios::binary);
        input.read(reinterpret_cast<char*>(rgb.data()), static_cast<std::streamsize>(rgb.size()));
        assert(input.gcount() == static_cast<std::streamsize>(rgb.size()));
        for (int mode = 0; mode < 2; ++mode) {
            auto pixels = rgb;
            if (mode == 1) enhanceRgbForTask(pixels.data(), w, h, FrameEnhanceMode::CurrencyColorBalance);
            FusionTrace trace;
            bool success = false;
            const auto boxes = fusion.run(yolo, qnn, ort, argv[1], argv[2], "libonnxruntime.so", "",
                                          pixels.data(), w, h, std::stof(argv[3]), std::stof(argv[4]),
                                          std::stof(argv[5]), std::stoi(argv[6]), classes, trace, &success);
            if (!success || !trace.detectorOk || trace.invalidOutput) {
                std::cerr << id << " detOk=" << trace.detectorOk << " clsRequested=" << trace.classifierRequested
                          << " invalidOutput=" << trace.invalidOutput << " classified=" << trace.classified << std::endl;
                return 12;
            }
            assert(static_cast<size_t>(trace.classified) == boxes.size());
            std::cout << id << "\t" << (mode ? "enhance" : "rgb") << "\t" << w << "\t" << h
                << "\t" << trace.detectorUs << "\t" << trace.classifierUs << "\t" << trace.classified;
            for (const auto& box : boxes) {
                const float sum = std::accumulate(box.clsProbs.begin(), box.clsProbs.end(), 0.0f);
                assert(std::abs(sum - 1.0f) < .001f);
                std::cout << "\t" << box.x1Norm << "," << box.y1Norm << "," << box.x2Norm << "," << box.y2Norm
                    << "," << box.detClassIdx << "," << box.detScore;
                for (int k = 0; k < classes; ++k) std::cout << "," << box.clsProbs[k];
                std::cout << "," << box.freeEnergy;
            }
            std::cout << "\n";
        }
    }
    ort.unloadAll();
    return 0;
}
