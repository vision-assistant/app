// Host smoke runner for public release assets. It must abort rather than silently simulate QNN.
#include "speech/tts/espeak_phonemizer.h"
#include "speech/stt/moonshine_stt.h"
#include "execution/ort_graph_executor.h"
#include "speech/tts/piper_tts.h"
#include "execution/qnn_graph_executor.h"
#include "vision/yolo_detector.h"
#include <algorithm>
#include <chrono>
#include <cmath>
#include <cstdlib>
#include <filesystem>
#include <fstream>
#include <iostream>
#include <sstream>

namespace va_native {
QnnGraphExecutor::~QnnGraphExecutor() = default;
bool QnnGraphExecutor::ensureLoaded(const std::string&,const std::string&,const std::string&,const std::string&) {
    std::abort();
}
bool QnnGraphExecutor::infer(const std::string&,const float* const*,const size_t*,size_t,
                             std::vector<std::vector<float>>&) { std::abort(); }
bool QnnGraphExecutor::getGraphIoMeta(const std::string&,QnnGraphIoMeta&) const { std::abort(); }
}

namespace {
using namespace va_native;
using Clock = std::chrono::steady_clock;
const std::string backend = "libonnxruntime.so";
auto elapsed(Clock::time_point t) {
    return std::chrono::duration_cast<std::chrono::microseconds>(Clock::now()-t).count();
}
template<typename T>
std::vector<T> load(const std::string& filename, size_t count) {
    std::vector<T> values(count);
    std::ifstream stream(filename, std::ios::binary);
    if (!stream.read(reinterpret_cast<char*>(values.data()),count*sizeof(T))) std::exit(25);
    return values;
}

int synthesize(QnnGraphExecutor& qnn, OrtGraphExecutor& ort) {
    EspeakPhonemizer phonemes;
    if (!phonemes.initialize("libespeak-ng.so",std::getenv("VA_TEST_ESPEAK_DATA"))) return 12;
    PiperTts voice;
    std::string id,text;
    float speed;
    while (std::cin >> id >> speed) {
        std::getline(std::cin >> std::ws, text);
        const auto start = Clock::now();
        const auto pcm = voice.synthesizeClause(qnn,ort,phonemes,".",backend,backend,"",text,1.f/speed);
        const auto micros = elapsed(start);
        if (pcm.empty()) return 13;
        std::ofstream(id+".s16",std::ios::binary).write(reinterpret_cast<const char*>(pcm.data()),pcm.size()*2);
        std::cout << id << "\t" << pcm.size() << "\t" << micros << "\n";
    }
    return 0;
}

int transcribe(QnnGraphExecutor& qnn, OrtGraphExecutor& ort, bool expectKv) {
    MoonshineStt stt;
    std::atomic<bool> stop{false};
    std::string id;
    size_t n;
    while (std::cin >> id >> n) {
        auto pcm = load<float>(id+".f32",n);
        bool ok=false;
        SttTrace trace{};
        const auto start=Clock::now();
        auto text = stt.transcribe(qnn,ort,".",backend,backend,"",pcm.data(),n,stop,&ok,trace);
        auto micros=elapsed(start);
        std::vector<OrtTensorMeta> bogus4s;
        if (ort.getInputMetas("stt_fe_4.0s", bogus4s)) return 16;
        std::replace(text.begin(),text.end(),'\n',' ');
        std::replace(text.begin(),text.end(),'\t',' ');
        std::cout << id << "\t" << ok << "\t" << trace.kv << "\t" << micros;
        for (int i=0; i<3; ++i) std::cout << "\t" << trace.state[i] << "\t" << trace.micros[i];
        std::cout << "\t" << text << std::endl;
        if (!ok || trace.kv != expectKv) return 14;
    }
    return 0;
}

int detect(QnnGraphExecutor& qnn, OrtGraphExecutor& ort, const std::string& model) {
    YoloDetector detector;
    const bool signs=model=="yolo11s-vietnam82";
    const int classes=signs?82:365;
    float conf,iou,margin;
    int size,maximum,w,h;
    if (!(std::cin >> conf >> iou >> margin >> size >> maximum)) return 19;
    std::vector<float> thresholds;
    if (!signs) for (int i=0;i<classes;++i) {
        float v;
        if (!(std::cin >> v)) return 20;
        thresholds.push_back(v);
    }
    std::string id;
    while (std::cin >> id >> w >> h) {
        auto pixels=load<uint8_t>(id+".rgb",3*w*h);
        std::string path=model+"/detector.onnx";
        SignDetectResult output;
        const auto start=Clock::now();
        if (signs) {
            output=detector.detectSignsWithRoiZoom(qnn,ort,model+"_onnx",path,backend,"",
                pixels.data(),w,h,size,classes,conf,iou,maximum,margin);
        } else {
            output.boxes=detector.detect(qnn,ort,model+"_onnx",path,backend,"",pixels.data(),w,h,
                size,classes,conf,iou,maximum,&output.inferSucceeded,thresholds);
        }
        const auto micros=elapsed(start);
        if (!output.inferSucceeded) return 15;
        std::cout << id << "\t" << micros << "\t" << output.placardEdgePassed << "\t"
                  << output.hadAmbiguousMargin << "\t" << output.boxes.size();
        for (const auto& b: output.boxes) {
            std::cout << "\t" << b.classId << "," << b.score << "," << b.x1Norm << "," << b.y1Norm
                      << "," << b.x2Norm << "," << b.y2Norm;
        }
        std::cout << std::endl;
    }
    return 0;
}
}

int main(int argc,char** argv) {
    if (argc!=2) return 10;
    std::cout.precision(9);
    const std::string task=argv[1];
    va_native::QnnGraphExecutor qnn;
    va_native::OrtGraphExecutor ort;
    if (task=="piper-vie") return synthesize(qnn,ort);
    if (task=="moonshine-tiny-vi") return transcribe(qnn,ort,false);
    if (task=="moonshine-kv") return transcribe(qnn,ort,true);
    if (task=="yoloe-11s" || task=="yolo11s-vietnam82") return detect(qnn,ort,task);
    return 11;
}
