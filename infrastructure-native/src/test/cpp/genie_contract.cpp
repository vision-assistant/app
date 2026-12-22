#include "vlm/genie_vlm_executor.h"
#include "vlm/vlm_text_stream.h"
#include "image/vision_prep.h"
#include "runtime/utf8_sanitizer.h"
#include <type_traits>
#include <cstring>
#include <cstdio>
#include <cstdlib>
#include <vector>
#include <iostream>
#include <cassert>
#include <filesystem>
#include <fstream>
static std::string tag="",writes="",chunks="",lastModelPath="";
static int gen=0,chat=0,resets=0;
static geniex_PowerMode lastPowerMode=GENIEX_POWER_MODE_LOW_POWER_SAVER;
static std::atomic<bool> killed{false};
static bool checkLiveAttempt0=false, checkFallbackAfterBefore=false;
// Host-only POSIX seam for the exact Android RAM bitmap implementation.
// No real GenieX or Android syscall is executed by this host contract test.
#include <array>
#include <cstddef>
static std::array<uint8_t,va_native::ScopedEphemeralBmp::kBytes> pages{};
static std::array<uint8_t,va_native::ScopedEphemeralBmp::kBytes> anchorPages{};
static bool active=false, aliasLive=false, mapped=false;
static bool anchorActive=false, anchorAliasLive=false, anchorMapped=false;
static size_t allocated=0, anchorAllocated=0;
static int fake_syscall(int code,const char*,int flags){
 assert(code==32 && flags==1);
 if (tag=="fd_fail") return -1;
 if (!active) { active=true; writes+="M"; return 42; }
 assert(!anchorActive);
 anchorActive=true; return 43;
}
static int fake_truncate(int fd, size_t size){
 assert((active && fd==42) || (anchorActive && fd==43));
 if(size && tag=="allocate_fail")return -1;
 assert(!size || size==pages.size());
 if (fd==42) {
  allocated=size;
  if(!size)pages.fill(0);
 } else {
  anchorAllocated=size;
  if(!size)anchorPages.fill(0);
 }
 return 0;
}
static void* fake_map(void*,size_t n,int prot,int attributes,int fd,int offset) {
 if (fd==42) {
  assert(!mapped&&active&&offset==0&&allocated==n&&n==pages.size()&&prot==3&&attributes==4);
  if (tag=="map_fail")return (void*)-1;
  mapped=true; return pages.data();
 }
 assert(!anchorMapped&&anchorActive&&fd==43&&offset==0&&anchorAllocated==n&&n==anchorPages.size()&&prot==3&&attributes==4);
 if (tag=="map_fail")return (void*)-1;
 anchorMapped=true; return anchorPages.data();
}
static int fake_unmap(void* address,size_t n) {
 if (address==pages.data()) {
  assert(mapped&&n==allocated);
  mapped=false;return 0;
 }
 assert(anchorMapped&&address==anchorPages.data()&&n==anchorAllocated);
 anchorMapped=false;return 0;
}
static int fake_link(const char* to,const char* name) {
 if (std::string(to)=="/proc/self/fd/42") {
  assert(active&&!aliasLive&&!mapped&&allocated==pages.size());
  assert(std::string(name)=="./va_vlm_512.bmp");
  if(tag=="link_fail")return -1;
  aliasLive=true;writes+="A";return 0;
 }
 assert(anchorActive&&!anchorAliasLive&&!anchorMapped&&anchorAllocated==anchorPages.size());
 assert(std::string(to)=="/proc/self/fd/43" && std::string(name)=="./va_vlm_anchor_512.bmp");
 if(tag=="link_fail")return -1;
 anchorAliasLive=true;return 0;
}
static int fake_unlink(const char* name) {
 if (std::string(name)=="./va_vlm_512.bmp") {
  assert(aliasLive && active);
  aliasLive=false;return 0;
 }
 assert(anchorAliasLive && anchorActive && std::string(name)=="./va_vlm_anchor_512.bmp");
 anchorAliasLive=false;return 0;
}
static int fake_close(int fd) {
 if (fd==42) {
  assert(active && !aliasLive && !allocated && !mapped);active=false;return 0;
 }
 assert(anchorActive && !anchorAliasLive && !anchorAllocated && !anchorMapped && fd==43);
 anchorActive=false;return 0;
}
#define syscall fake_syscall
#define ftruncate fake_truncate
#define close fake_close
#define mmap fake_map
#define munmap fake_unmap
#define symlink fake_link
#define unlink fake_unlink
#include "image/ram_photo.cpp"
#undef unlink
#undef symlink
#undef munmap
#undef mmap
#undef close
#undef ftruncate
#undef syscall
static void validateImage(){
 using va_native::ScopedEphemeralBmp;
 std::vector<uint8_t> rgb(512*512*3);
 for(size_t i=0;i<rgb.size();++i) rgb[i]=(i*17+i/137)%256;
 std::vector<uint8_t> bmp(ScopedEphemeralBmp::kBytes+1,255);
 assert(!ScopedEphemeralBmp::encode(nullptr,rgb.size(),bmp.data(),bmp.size()));
 assert(!ScopedEphemeralBmp::encode(rgb.data(),rgb.size()-1,bmp.data(),bmp.size()));
 assert(!ScopedEphemeralBmp::encode(rgb.data(),rgb.size(),bmp.data(),bmp.size()-2));
 assert(ScopedEphemeralBmp::encode(rgb.data(),rgb.size(),bmp.data(),bmp.size()));
 assert(bmp.back()==255 && bmp[0]=='B' && bmp[1]=='M' && bmp[10]==54 && bmp[28]==24);
 const auto word = [&](size_t at){uint32_t v=0;std::memcpy(&v,bmp.data()+at,4);return v;};
 assert(word(2)==ScopedEphemeralBmp::kBytes&&word(18)==512&&word(22)==512&&word(34)==rgb.size());
 for(size_t y=0;y<512;++y)for(size_t x=0;x<512;++x)for(size_t b=0;b<3;++b){
   assert(bmp[54+((511-y)*512+x)*3+2-b]==rgb[(y*512+x)*3+b]);
 }
}
int32_t init_(){return 0;}
int32_t deinit_(){return 0;}
void free_(void* x){std::free(x);}
static int lastContext = 0;
static int createCalls = 0;
int32_t create_(const geniex_VlmCreateInput* in, geniex_VLM** out) {
 assert(in && out);
 ++createCalls;
 if (in->plugin_id && std::strcmp(in->plugin_id, "qairt") == 0) {
  // Real libgeniex_plugin_qairt.so returns GENIEX_ERR_NOT_SUPPORTED (-100016) if n_ctx != 0 or n_gpu_layers != 0.
  if (in->config.n_ctx != 0 || in->config.n_gpu_layers != 0) return -100016;
 }
 lastContext = in->config.n_ctx;
 lastPowerMode = in->config.power_mode;
 lastModelPath = in->model_path ? in->model_path : "";
 *out = (geniex_VLM*)0x789;
 return 0;
}
int32_t destroy_(geniex_VLM*){return 0;}
int32_t reset_(geniex_VLM*){++resets;return 0;}
int32_t chat_(geniex_VLM*,const geniex_VlmApplyChatTemplateInput*,geniex_VlmApplyChatTemplateOutput* o){
 ++chat;
 if(chat==1&&(tag=="template"||tag=="link_fail"))return -3;
 o->formatted_text=strdup("token");return 0;
}
static std::string lastPromptUtf8;
static int lastImageCount = 0;
int32_t gen_(geniex_VLM*,const geniex_VlmGenerateInput* i,geniex_VlmGenerateOutput* o){
 assert(i && i->config && i->config->sampler_config);
 lastPromptUtf8 = i->prompt_utf8 ? i->prompt_utf8 : "";
 lastImageCount = i->config->image_count;
 const auto& sampler = *i->config->sampler_config;
 assert(sampler.temperature == 0.0f && sampler.top_k == 1 && sampler.top_p == 1.0f);
 assert(sampler.repetition_penalty == 1.05f && sampler.seed == 42);
 ++gen;
 if(tag=="loop" || tag=="loop_error"){
  const std::string line = "Công ty điện lực.\n";
  for(int n=0;n<5;n++){
   assert(i->on_token("Công ty ",i->user_data));
   assert(i->on_token("điện lực.\n",i->user_data));
   assert(chunks==line);
  }
  if(tag=="loop_error")return -9;
  o->full_text=strdup((line+line+line+line+line).c_str());
  return 0;
 }
 if(gen==1&&tag=="before")return -3;
 if((gen==1&&(tag=="after"||tag=="cancel"||tag=="follow_fail"))||tag=="both"){
  i->on_token("Vật ở bên trái. ",i->user_data);
  if(checkLiveAttempt0){assert(chunks=="Vật ở bên trái. ");}
  if(tag=="cancel")killed.store(true);
  return -9;
 }
 if(tag=="length")o->profile_data.stop_reason="length";
 if(tag=="stop")o->profile_data.stop_reason="user";
 if(tag=="limit")o->profile_data.generated_tokens=128;
 if(tag=="explicit_eos"){
  o->profile_data.generated_tokens=128;
  o->profile_data.stop_reason="eos";
 }
 i->on_token("Vật ở bên phải.",i->user_data);
 if(checkLiveAttempt0 && gen==1){assert(chunks.find("Vật ở bên phải.")!=std::string::npos);}
 if(checkFallbackAfterBefore && gen>=2){assert(chunks.find("Vật ở bên phải.")!=std::string::npos);}
 if(tag=="callback_only")return 0;
 o->full_text=strdup("Vật ở bên phải.");return 0;
}
void* dlsym(void*,const char* nm){
 #define SYM(name,fn) if(std::strcmp("geniex_"#name,nm)==0){ static_assert(std::is_same<decltype(&geniex_##name),decltype(&fn)>::value);return (void*)&fn; }
 SYM(init,init_);SYM(deinit,deinit_);SYM(free,free_);
 SYM(vlm_create,create_);SYM(vlm_destroy,destroy_);SYM(vlm_reset,reset_);
 SYM(vlm_apply_chat_template,chat_);SYM(vlm_generate,gen_);
 return nullptr;
}
static void checkTextStream() {
 const std::string line = "Tiền điện trong tháng này.\n";
 const std::string row = "Sữa tươi  2 x 12.000  24.000\n";
 const std::string invoice = row + row + "Cà phê  15.000\n" + row + "Tổng cộng 87.000";
 auto check = [](const std::string& raw, const std::string& expected, bool limited=false) {
  for (size_t stride : {size_t(1),size_t(7),raw.size()}) {
   va_native::VlmTextStream stream;
   std::string watched;
   auto consume = [&](const std::string& chunk){
    assert(!chunk.empty() && va_native::sanitizeUtf8(chunk)==chunk);
    watched += chunk;
    assert(expected.compare(0,watched.size(),watched)==0);
    return true;
   };
   for (size_t i=0;i<raw.size();i+=stride) assert(stream.append(raw.substr(i,stride),consume));
   assert(stream.finish(raw.c_str(),limited,consume));
   assert(stream.text()==expected && watched==expected);
   assert(stream.suppressed()==(raw!=expected));
  }
 };
 check(invoice,invoice);
 check(row+row+row,row+row+row);
 check(line+line,line+line);
 check(line+line+line+"Hết trang",line+line+line+"Hết trang");
 check(line+line+line+line,line);
 check("Trang một\n"+line+line+line+"Tiền đ","Trang một\n"+line,true);
 check(line+row+line+row+line+row,line+row,true);
 check("Tổng cộng 000 000 000 000 000 000","Tổng cộng 000 000 000 000 000 000");
 va_native::VlmTextStream justFinal;
 std::string actual;
 assert(justFinal.finish((line+line+line).c_str(),false,[&](const std::string& s){actual+=s;return true;}));
 assert(actual==line);
}
int main(int argc,char**argv){
 checkTextStream();
 if(argc!=2)return 80;
 validateImage();
 const uint16_t chars[]={0x1ec7,0xd83d,0xde42,0,0xd83d,0x0021,0xdfff};
 assert(va_native::utf16ToUtf8(chars,7)==u8"ệ🙂��!�");
 va_native::GenieVlmExecutor ex;
 std::vector<uint8_t> rgb(512*512*3);
 static_assert(va_native::VlmExecConfig::kDefaultContextTokens == 4096);
 createCalls = 0;
 if(!ex.load(".", ".", "qairt", "NPU", 0,"."))return 82;
 assert(lastContext == 0 && createCalls == 1);
 // Repeat load with identical logical context (0 -> 4096) hits cache; changing logical context reloads cleanly.
 assert(ex.load(".", ".", "qairt", "NPU", 4096, ".") && lastContext == 0 && createCalls == 1);
 assert(ex.load(".", ".", "qairt", "NPU", 2048, ".") && lastContext == 0 && createCalls == 2);
 assert(ex.load(".", ".", "qairt", "NPU", 4096, ".") && lastContext == 0 && createCalls == 3);
 for(int j=0;j<3;++j){
  tag=j?"ok":argv[1];writes.clear();gen=chat=resets=0;killed=false;chunks.clear();
  if(j==2){ex.unload();if(!ex.load(".", ".", "qairt", "NPU", 0,"."))return 83;}
  const bool follow = tag == "follow_fail";
  // #AUDIT-APP-1: attempt 0 + hasImage + !bmpGuard.named() streams live immediately;
  // fallback retry (attempt 1) only triggers when attempt 0 fails BEFORE emitting any token.
  checkLiveAttempt0 = (j == 0 && (tag == "ok" || tag == "after"));
  checkFallbackAfterBefore = (j == 0 && tag == "before");
  auto full=ex.generate(follow?nullptr:rgb.data(),!follow,"S","Q",128,!follow,killed,[](const std::string& s){if(tag=="reject")return false;chunks+=s;return true;});
  checkLiveAttempt0 = false;
  checkFallbackAfterBefore = false;
  if(j==0 && tag=="ok"){assert(chunks=="Vật ở bên phải.");assert(gen==1);}
  if(j==0 && tag=="after"){assert(chunks=="Vật ở bên trái. ");assert(gen==1);assert(full.empty());}
  if(j==0 && tag=="before"){assert(chunks=="Vật ở bên phải.");assert(gen==2);assert(full=="Vật ở bên phải.");}
  assert(!active && !mapped && !aliasLive && allocated==0);
  for(auto byte:pages)assert(byte==0);
  std::cout<<argv[1]<<"\t"<<j<<"\t"<<writes<<"\t"<<chat<<"\t"<<gen<<"\t"<<resets<<"\t"<<killed<<"\t"<<chunks<<"\t"<<full<<"\t"<<ex.wasLastTruncated()<<"\t"<<ex.completed()<<"\n";
 }
 // #R1 + QAIRT KV-cache prefix invariant: Text-only follow-up preserves full Turn-1 prefix in prompt_utf8 + reattaches retainedAnchorBmp_
 tag="ok";gen=chat=resets=0;killed=false;chunks.clear();lastPromptUtf8.clear();lastImageCount=0;
 auto textOnly=ex.generate(nullptr,false,"S","Hỏi thêm",64,false,killed,[](const std::string& s){chunks+=s;return true;});
 assert(gen==1 && chunks=="Vật ở bên phải." && textOnly=="Vật ở bên phải.");
 assert(lastPromptUtf8 == "tokenVật ở bên phải.<|im_end|>\ntoken" && lastImageCount == 1);
 // A capped output invalidates history. A plugin error after a loop is still an error.
 for (const char* scenario : {"loop", "loop_error"}) {
  tag=scenario;gen=chat=resets=0;killed=false;chunks.clear();
  const auto guarded=ex.generate(rgb.data(),true,"S","Q",128,true,killed,[](const std::string& s){chunks+=s;return true;});
  assert(gen==1 && !killed && !anchorActive && chunks=="Công ty điện lực.\n");
  if(tag=="loop")assert(guarded==chunks && ex.completed() && ex.wasLastTruncated());
  else assert(guarded.empty() && !ex.completed());
  tag="ok";chunks.clear();
  const auto fresh=ex.generate(rgb.data(),true,"S","Q",128,true,killed,[](const std::string& s){chunks+=s;return true;});
  assert(fresh=="Vật ở bên phải." && chunks==fresh && !ex.wasLastTruncated() && ex.completed());
  assert(lastPromptUtf8=="token" && resets==2);
 }
 // GenieVlmExecutor::setThermalLevel maps Normal/Throttling/Severe to BURST/SUSTAINED_HIGH_PERFORMANCE/BALANCED.
 ex.unload();
 assert(!anchorActive && !anchorMapped && !anchorAliasLive && anchorAllocated == 0);
 for(auto byte:anchorPages)assert(byte==0);
 ex.setThermalLevel(0);
 assert(ex.load(".", ".", "qairt", "NPU", 0, ".") && lastPowerMode == GENIEX_POWER_MODE_BURST);
 ex.unload();
 ex.setThermalLevel(1);
 assert(ex.load(".", ".", "qairt", "NPU", 0, ".") && lastPowerMode == GENIEX_POWER_MODE_SUSTAINED_HIGH_PERFORMANCE);
 ex.unload();
 ex.setThermalLevel(2);
 assert(ex.load(".", ".", "qairt", "NPU", 0, ".") && lastPowerMode == GENIEX_POWER_MODE_BALANCED);
 ex.unload();

 // QAIRT prefers non-empty genie_config_lade.json over genie_config.json, with fallback when empty/absent.
 {
  namespace fs = std::filesystem;
  const fs::path ladeDir = fs::temp_directory_path() / "va_genie_lade_contract";
  fs::remove_all(ladeDir);
  fs::create_directories(ladeDir);
  std::ofstream(ladeDir / "genie_config.json") << "{}";
  std::ofstream(ladeDir / "vision_encoder.bin") << "{}";
  std::ofstream(ladeDir / "tokenizer.json") << "{}";
  std::ofstream(ladeDir / "genie_config_lade.json") << "{}";
  lastModelPath.clear();
  assert(ex.load(ladeDir.string(), ".", "qairt", "NPU", 0, "."));
  assert(lastModelPath.find("genie_config_lade.json") != std::string::npos);
  ex.unload();
  fs::remove(ladeDir / "genie_config_lade.json");
  std::ofstream(ladeDir / "genie_config_lade.json"); // 0-byte file falls back to genie_config.json
  lastModelPath.clear();
  assert(ex.load(ladeDir.string(), ".", "qairt", "NPU", 0, "."));
  assert(lastModelPath.find("genie_config_lade.json") == std::string::npos);
  assert(lastModelPath.find("genie_config.json") != std::string::npos);
  ex.unload();
  // Non-QAIRT (llama_cpp) passes explicit n_ctx through to geniex_vlm_create.
  std::ofstream(ladeDir / "model.gguf") << "{}";
  std::ofstream(ladeDir / "mmproj-vis.gguf") << "{}";
  assert(ex.load(ladeDir.string(), ".", "llama_cpp", "GPU", 2048, ".") && lastContext == 2048);
  assert(ex.load(ladeDir.string(), ".", "llama_cpp", "GPU", 4096, ".") && lastContext == 4096);
  ex.unload();
  fs::remove_all(ladeDir);
 }
}
