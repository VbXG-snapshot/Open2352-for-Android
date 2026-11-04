// SPDX-License-Identifier: Apache-2.0
#include "open2352/extraction.hpp"
#include "open2352/cache_probe.hpp"
#include "open2352/playback.hpp"
#include <android/log.h>
#include <chrono>
#include <cstdarg>
#include <cstdio>
#include <ctime>
#include <string>
#include <jni.h>
#include <limits>
#include <memory>
#include <mutex>
#include <unordered_map>
using namespace open2352;
namespace {
// #region agent log (field diagnostics: logcat + DiagLog session file)
std::mutex diag_mutex;
std::string diag_path;
__attribute__((format(printf, 2, 3))) void diag(int priority, const char *format, ...) {
  char line[768];
  va_list args;
  va_start(args, format);
  std::vsnprintf(line, sizeof line, format, args);
  va_end(args);
  __android_log_write(priority, "Open2352.Playback", line);
  std::lock_guard<std::mutex> lock(diag_mutex);
  if (diag_path.empty()) return;
  if (auto *out = std::fopen(diag_path.c_str(), "a")) {
    const auto now = std::chrono::system_clock::to_time_t(std::chrono::system_clock::now());
    std::tm local{};
    localtime_r(&now, &local);
    char stamp[32];
    std::strftime(stamp, sizeof stamp, "%m-%d %H:%M:%S", &local);
    std::fprintf(out, "%s native %c Open2352.Playback: %s\n", stamp,
                 priority >= ANDROID_LOG_WARN ? 'W' : 'I', line);
    std::fclose(out);
  }
}
// #endregion
struct Clock final : MonotonicClock {
  std::int64_t now_ms() const noexcept override {
    return std::chrono::duration_cast<std::chrono::milliseconds>(
               std::chrono::steady_clock::now().time_since_epoch())
        .count();
  }
};
struct PlaybackState {
  Clock clock;
  SharedBudget budget;
  ReadSession reader;
  PlaybackSession session;
  DeviceIdentity identity;
  PlaybackState(AudioRange audio, DeviceIdentity device,
                const Cancellation &stop)
      : budget(ExtractionPolicy{}, clock), reader(device, audio, budget, stop),
        session(audio, reader, budget, clock, stop), identity(device) {}
};
struct TaskState {
  Clock clock;
  SharedBudget budget;
  DeviceIdentity identity{};
  bool probe_ran{false};
  CacheProbeResult probe{};
  std::vector<std::uint8_t> interrupted_evidence;
  AudioRange interrupted_range{};
  TaskState() : budget(ExtractionPolicy{}, clock) {}
};
struct Handle {
  Cancellation cancellation;
  std::unique_ptr<PlaybackState> playback;
  std::unique_ptr<TaskState> task;
};
std::mutex handles_mutex;
std::unordered_map<jlong, std::shared_ptr<Handle>> handles;
jlong next_handle = 1;
void fail(JNIEnv *env, const char *message) {
  if (env->ExceptionCheck())
    return;
  auto type = env->FindClass("java/lang/IllegalStateException");
  if (type) {
    env->ThrowNew(type, message);
    env->DeleteLocalRef(type);
  }
}
std::shared_ptr<Handle> acquire(JNIEnv *env, jlong id) {
  std::lock_guard<std::mutex> lock(handles_mutex);
  auto found = handles.find(id);
  if (found == handles.end()) {
    fail(env, "Invalid native handle");
    return {};
  }
  return found->second;
}
jlongArray report(JNIEnv *env, const ExtractionResult &result) {
  const jlong fields[]{static_cast<jlong>(result.quality),
                       static_cast<jlong>(result.termination),
                       result.reads,
                       result.recoveries,
                       result.suspects.empty()
                           ? -1
                           : static_cast<jlong>(result.suspects[0].reason),
                       result.output_range.begin.value,
                       result.output_range.end.value};
  auto array = env->NewLongArray(7);
  if (array)
    env->SetLongArrayRegion(array, 0, 7, fields);
  return array;
}
struct Backend final : ReadBackend, PcmSink {
  JNIEnv *env;
  jobject callbacks;
  DeviceIdentity identity;
  jmethodID read_method, error_method, append_method, phase_method, dispatched_method;
  bool dispatched{false};
  AudioRange evidence_range{};
  std::vector<std::uint8_t> evidence;
  bool evidence_invalid{false};
#ifndef NDEBUG
  // Optional v3 debug envelope; caller reserves native + Java + immutable-copy memory.
  std::array<jlong, 483> *candidate_wire{nullptr};
  bool wants_candidate_diagnostics() const noexcept override { return candidate_wire != nullptr; }
  void candidate_diagnostic(Lba lba, const SectorConsensus::Support &support,
                            std::uint32_t observations, std::uint32_t epochs,
                            bool seam_present) noexcept override {
    if (!candidate_wire) return;
    auto &values = *candidate_wire;
    if (values[1] == 32) { ++values[2]; return; }
    const auto offset = static_cast<std::size_t>(3 + values[1]++ * 15);
    values[offset] = lba.value;
    values[offset + 1] = support.count; values[offset + 2] = support.selected;
    values[offset + 3] = support.accepted ? 1 : 0; values[offset + 4] = seam_present ? 1 : 0;
    values[offset + 5] = observations; values[offset + 6] = epochs;
    for (std::size_t i = 0; i < 4; ++i) {
      values[offset + 7 + i * 2] = support.observations[i];
      values[offset + 8 + i * 2] = support.epochs[i];
    }
  }
#endif
  void observed_position_evidence(SectorPositionEvidence fact) noexcept override { position_evidence(fact); }
  void accepted_position_evidence(SectorPositionEvidence fact) noexcept override { position_evidence(fact); }
  void position_evidence(SectorPositionEvidence fact) noexcept override {
    if (evidence.empty()) return;
    if (!fact.valid_for(evidence_range)) { evidence_invalid = true; return; }
    const auto index = static_cast<std::size_t>(fact.lba.value - evidence_range.begin.value);
    const auto width = evidence.size() / 4;
    const auto mask = static_cast<std::uint8_t>(1U << (index % 8));
    const auto byte = index / 8;
    if (fact.observed) evidence[byte] |= mask;
    if (fact.basis != RecoveryBasis::None && (evidence[byte] & mask) != 0) {
      evidence[width + byte] |= mask;
      evidence[2 * width + byte] &= static_cast<std::uint8_t>(~mask);
      evidence[3 * width + byte] &= static_cast<std::uint8_t>(~mask);
      evidence[(fact.basis == RecoveryBasis::QualifiedEpochs ? 3 : 2) * width + byte] |= mask;
    }
  }
  bool last_read_dispatched() const noexcept override { return dispatched; }
  Clock clock;
  Backend(JNIEnv *e, jobject c, DeviceIdentity i)
      : env(e), callbacks(c), identity(i) {
    auto type = env->GetObjectClass(callbacks);
    read_method = env->GetMethodID(type, "readOnce", "(IIJJ)[B");
    error_method = env->GetMethodID(type, "errorCode", "()I");
    dispatched_method = env->GetMethodID(type, "readDispatched", "()Z");
    append_method = env->GetMethodID(type, "append", "(I[B)V");
    phase_method = env->GetMethodID(type, "setReadPhase", "(I)V");
    env->DeleteLocalRef(type);
  }
  SectorCount maximum_sectors() const noexcept override { return {32}; }
  ReadResponse read_once(const ReadRequest &request,
                         const Cancellation &stop) override {
    dispatched = false;
    ReadResponse response;
    response.observation = {request.range,       identity,
                            request.sequence,    request.pass,
                            request.cache_epoch, 0};
    if (stop.requested()) {
      response.error = ReadError::Cancelled;
      return response;
    }
    const auto count = request.range.end.value - request.range.begin.value;
    if (env->ExceptionCheck() ||
        request.range.begin.value > std::numeric_limits<jint>::max() ||
        count <= 0 || count > 32) {
      response.error = ReadError::InvalidRange;
      return response;
    }
    env->CallVoidMethod(callbacks, phase_method,
                        static_cast<jint>(request.pass));
    if (env->ExceptionCheck()) {
      response.error = ReadError::Protocol;
      return response;
    }
    const auto started = clock.now_ms();
    auto bytes = static_cast<jbyteArray>(env->CallObjectMethod(
        callbacks, read_method, static_cast<jint>(request.range.begin.value),
        static_cast<jint>(count),
        static_cast<jlong>(request.deadline.milliseconds),
        static_cast<jlong>(request.maximum_response_bytes.value)));
    response.observation.elapsed_ms =
        static_cast<std::uint64_t>(clock.now_ms() - started);
    if (env->ExceptionCheck()) {
      response.error = ReadError::Protocol;
      return response;
    }
    dispatched = env->CallBooleanMethod(callbacks, dispatched_method) == JNI_TRUE;
    if (env->ExceptionCheck()) {
      if (bytes) env->DeleteLocalRef(bytes);
      response.error = ReadError::Protocol;
      return response;
    }
    if (!bytes) {
      const auto code = env->CallIntMethod(callbacks, error_method);
      response.error = code >= 1 && code <= 18 ? static_cast<ReadError>(code)
                                               : ReadError::Protocol;
      return response;
    }
    const auto length = env->GetArrayLength(bytes);
    if (length != count * bytes_per_sector ||
        static_cast<std::uint64_t>(length) >
            request.maximum_response_bytes.value) {
      response.error = ReadError::MalformedResponse;
    } else {
      try {
        response.pcm.resize(static_cast<std::size_t>(length));
        env->GetByteArrayRegion(bytes, 0, length,
                                reinterpret_cast<jbyte *>(response.pcm.data()));
        if (env->ExceptionCheck())
          response.error = ReadError::Protocol;
      } catch (...) {
        env->DeleteLocalRef(bytes);
        throw;
      }
    }
    env->DeleteLocalRef(bytes);
    return response;
  }
  ReadError append(AudioRange range, const std::uint8_t *pcm,
                   ByteCount bytes) override {
    if (env->ExceptionCheck() ||
        bytes.value >
            static_cast<std::uint64_t>(std::numeric_limits<jsize>::max()))
      return ReadError::Protocol;
    auto array = env->NewByteArray(static_cast<jsize>(bytes.value));
    if (!array)
      return ReadError::MemoryLimit;
    env->SetByteArrayRegion(array, 0, static_cast<jsize>(bytes.value),
                            reinterpret_cast<const jbyte *>(pcm));
    if (!env->ExceptionCheck())
      env->CallVoidMethod(callbacks, append_method,
                          static_cast<jint>(range.begin.value), array);
    env->DeleteLocalRef(array);
    return env->ExceptionCheck() ? ReadError::Protocol : ReadError::None;
  }
};
struct EmptyBackend final : ReadBackend, PcmSink {
  SectorCount maximum_sectors() const noexcept override { return {32}; }
  ReadResponse read_once(const ReadRequest &, const Cancellation &) override {
    return {};
  }
  ReadError append(AudioRange, const std::uint8_t *, ByteCount) override {
    return ReadError::Protocol;
  }
};
} // namespace
extern "C" JNIEXPORT jlong JNICALL
Java_org_open2352_player_rip_secure_NativeBridge_create(JNIEnv *env, jobject) {
  try {
    auto handle = std::make_shared<Handle>();
    std::lock_guard<std::mutex> lock(handles_mutex);
    if (next_handle == std::numeric_limits<jlong>::max()) {
      fail(env, "Handle limit");
      return 0;
    }
    const auto id = next_handle++;
    handles.emplace(id, std::move(handle));
    return id;
  } catch (...) {
    fail(env, "Native allocation failed");
    return 0;
  }
}
extern "C" JNIEXPORT void JNICALL
Java_org_open2352_player_rip_secure_NativeBridge_cancel(JNIEnv *env, jobject,
                                                        jlong id) {
  auto handle = acquire(env, id);
  if (handle)
    handle->cancellation.cancel();
}
extern "C" JNIEXPORT void JNICALL
Java_org_open2352_player_rip_secure_NativeBridge_destroy(JNIEnv *, jobject,
                                                         jlong id) {
  std::lock_guard<std::mutex> lock(handles_mutex);
  handles.erase(id);
}
extern "C" JNIEXPORT jlongArray JNICALL
Java_org_open2352_player_rip_secure_NativeBridge_strictUnknown(
    JNIEnv *env, jobject, jlong id, jint begin, jint end) {
  auto handle = acquire(env, id);
  if (!handle)
    return nullptr;
  try {
    Clock clock;
    DeviceIdentity identity{0, 0, 0, 1};
    AudioRange range{{begin}, {end}};
    ExtractionPolicy strict_policy;
    strict_policy.publication_policy = PublicationPolicy::RequireQualifiedCache;
    ExtractionSession session(identity, range, strict_policy, {identity}, clock,
                              handle->cancellation);
    EmptyBackend backend;
    return report(env, session.extract(backend, range, backend));
  } catch (...) {
    fail(env, "Native extraction exception");
    return nullptr;
  }
}

extern "C" JNIEXPORT jlongArray JNICALL
Java_org_open2352_player_rip_secure_NativeBridge_extract(
    JNIEnv *env, jobject, jlong id, jobject callbacks, jint begin, jint end,
    jint audio_begin, jint audio_end, jlong generation, jboolean fast,
    jlongArray identity_wire, jlongArray evaluation_wire) {
  auto handle = acquire(env, id);
  if (!handle || !callbacks) {
    fail(env, "Invalid extraction callbacks");
    return nullptr;
  }
  try {
    Clock clock;
    DeviceIdentity identity{0, 0, 0, static_cast<std::uint64_t>(generation)};
    jlong keys[4]{};
    bool identified = generation > 0 && identity_wire && env->GetArrayLength(identity_wire) == 4;
    if (identified) {
      env->GetLongArrayRegion(identity_wire, 0, 4, keys);
      const bool session_identity = !env->ExceptionCheck() && keys[0] >= 0 && keys[1] >= 0 &&
                   keys[2] >= 0 && keys[3] == generation;
      identified = session_identity && keys[0] > 0 && keys[1] > 0 && keys[2] > 0;
      if (session_identity)
        identity = {static_cast<std::uint64_t>(keys[0]), static_cast<std::uint64_t>(keys[1]),
                    static_cast<std::uint64_t>(keys[2]), static_cast<std::uint64_t>(keys[3])};
    }
    CacheEvaluation evaluation{identity};
    if (identified && evaluation_wire && env->GetArrayLength(evaluation_wire) == 8) {
      jlong fields[8]{};
      env->GetLongArrayRegion(evaluation_wire, 0, 8, fields);
      const bool matching = fields[0] == keys[0] && fields[1] == keys[1] &&
                            fields[2] == keys[2] && fields[3] == keys[3];
      const bool bounds = fields[6] >= 0 && fields[6] <= 4096 && fields[7] >= 0 && fields[7] <= 4096;
      const bool noncaching = fields[4] == 2 && fields[6] == 0 && fields[7] == 0;
      const bool eviction = bounds && fields[4] == 3 && fields[6] > 0 && fields[6] + fields[7] + 32 <= 4096;
      if (!env->ExceptionCheck() && matching && fields[5] > 0 && bounds && (noncaching || eviction))
        evaluation = {identity, static_cast<CacheState>(fields[4]), static_cast<std::uint64_t>(fields[5]),
                      {static_cast<std::uint32_t>(fields[6])}, {static_cast<std::uint32_t>(fields[7])}};
    }
    AudioRange audio{{audio_begin}, {audio_end}}, track{{begin}, {end}};
    Backend backend(env, callbacks, identity);
    if (env->ExceptionCheck())
      return nullptr;
    if (!handle->task) handle->task = std::make_unique<TaskState>();
    if (handle->task->probe_ran && handle->task->identity != identity) {
      fail(env, "Stale task identity"); return nullptr;
    }
    ExtractionPolicy legacy_policy;
    legacy_policy.publication_policy = PublicationPolicy::RequireQualifiedCache;
    ExtractionSession session(identity, audio, legacy_policy, evaluation, handle->task->clock,
                              handle->cancellation, handle->task->budget);
    auto result = session.extract(backend, track, backend, fast == JNI_TRUE);
    if (env->ExceptionCheck())
      return nullptr;
    return report(env, result);
  } catch (...) {
    fail(env, "Native extraction exception");
    return nullptr;
  }
}

extern "C" JNIEXPORT void JNICALL
Java_org_open2352_player_rip_secure_NativeBridge_reserveEvidence(JNIEnv *env, jobject, jlong id, jlong bytes) {
  auto handle = acquire(env, id);
  if (!handle || bytes <= 0 || bytes > 1000000) { fail(env, "Invalid task evidence reservation"); return; }
  try {
    if (!handle->task) handle->task = std::make_unique<TaskState>();
    if (!handle->task->budget.reserve({static_cast<std::uint64_t>(bytes)}))
      fail(env, "Task evidence memory limit");
  } catch (...) { fail(env, "Task evidence allocation failure"); }
}

extern "C" JNIEXPORT jbyteArray JNICALL
Java_org_open2352_player_rip_secure_NativeBridge_takeInterruptedEvidence(
    JNIEnv *env, jobject, jlong id, jint begin, jint end) {
  auto handle = acquire(env, id);
  if (!handle) return nullptr;
  if (!handle->task || handle->task->interrupted_evidence.empty()) return env->NewByteArray(0);
  auto &task = *handle->task;
  if (task.interrupted_range.begin.value != begin || task.interrupted_range.end.value != end) {
    fail(env, "Interrupted evidence range mismatch"); return nullptr;
  }
  const auto width = task.interrupted_evidence.size() / 4;
  if (!task.budget.reserve({static_cast<std::uint64_t>(width)})) {
    fail(env, "Interrupted evidence transfer memory limit"); return nullptr;
  }
  auto output = env->NewByteArray(static_cast<jsize>(width));
  if (output) env->SetByteArrayRegion(output, 0, static_cast<jsize>(width),
      reinterpret_cast<const jbyte *>(task.interrupted_evidence.data()));
  if (!output || env->ExceptionCheck()) {
    task.budget.release({static_cast<std::uint64_t>(width)}); return nullptr;
  }
  const auto native_bytes = task.interrupted_evidence.size();
  std::vector<std::uint8_t>().swap(task.interrupted_evidence);
  task.budget.release({static_cast<std::uint64_t>(native_bytes)});
  // Java observations retained until task cleanup; no Kotlin copy or resolution planes.
  return output;
}

// v2 is separate from the legacy seven-field ABI; old callers cannot widen policy.
extern "C" JNIEXPORT jobjectArray JNICALL
Java_org_open2352_player_rip_secure_NativeBridge_extractV2(
    JNIEnv *env, jobject, jlong id, jobject callbacks, jint begin, jint end,
    jint audio_begin, jint audio_end, jlong generation, jint version, jint policy_id,
    jboolean fast, jlongArray identity_wire, jlongArray evaluation_wire) {
  auto handle = acquire(env, id);
  const auto publication = publication_policy_from_wire(static_cast<std::uint32_t>(policy_id));
#ifndef NDEBUG
  const bool debug_extension = version == 3;
#else
  const bool debug_extension = false;
#endif
  if (!handle || !callbacks || (version != 2 && !debug_extension) || !publication || begin < 0 || end <= begin ||
      static_cast<std::int64_t>(end) - begin > 1000000 || audio_begin < 0 || audio_begin > begin ||
      audio_end < end || generation <= 0 || !identity_wire || env->GetArrayLength(identity_wire) != 4 ||
      !evaluation_wire || env->GetArrayLength(evaluation_wire) != 8) {
    fail(env, "Invalid v2 extraction input"); return nullptr;
  }
  try {
    jlong keys[4]{}, fields[8]{};
    env->GetLongArrayRegion(identity_wire, 0, 4, keys);
    env->GetLongArrayRegion(evaluation_wire, 0, 8, fields);
    if (env->ExceptionCheck()) return nullptr;
    if (keys[0] < 0 || keys[1] < 0 || keys[2] < 0 || keys[3] != generation) {
      fail(env, "Invalid v2 identity"); return nullptr;
    }
    DeviceIdentity identity{static_cast<std::uint64_t>(keys[0]), static_cast<std::uint64_t>(keys[1]),
      static_cast<std::uint64_t>(keys[2]), static_cast<std::uint64_t>(keys[3])};
    if (!handle->task) handle->task = std::make_unique<TaskState>();
    auto &task = *handle->task;
    if (task.probe_ran && task.identity != identity) { fail(env, "Stale task identity"); return nullptr; }
    CacheAssessment assessment;
    assessment.identity = identity;
    if (task.probe_ran) assessment = task.probe.assessment;
    const bool matching = fields[0] == keys[0] && fields[1] == keys[1] &&
      fields[2] == keys[2] && fields[3] == keys[3];
    if (fields[4] != 0) {
      const bool bounds = fields[6] >= 0 && fields[6] <= 4096 && fields[7] >= 0 && fields[7] <= 4096;
      const bool valid = (fields[4] == 2 && fields[6] == 0 && fields[7] == 0) ||
        (fields[4] == 3 && fields[6] > 0 && fields[6] + fields[7] + 32 <= 4096);
      if (!matching || !bounds || !valid || fields[5] <= 0 || keys[0] <= 0 || keys[1] <= 0 || keys[2] <= 0) {
        fail(env, "Invalid v2 qualification"); return nullptr;
      }
      assessment.execution = ProbeExecution::Completed;
      assessment.method_version = 1;
      assessment.qualification = CacheEvaluation{identity, static_cast<CacheState>(fields[4]),
        static_cast<std::uint64_t>(fields[5]), {static_cast<std::uint32_t>(fields[6])},
        {static_cast<std::uint32_t>(fields[7])}};
    }
    const auto bytes = static_cast<std::uint64_t>((end - begin + 7) / 8) * 4;
    // Native storage + returned Java plane + immutable Kotlin copy retained until job cleanup.
    const ByteCount retained{bytes * 2};
    if (!task.budget.reserve(retained)) { fail(env, "Evidence memory limit"); return nullptr; }
    struct TransferCharge { SharedBudget &budget; ByteCount amount; bool transferred{false};
      ~TransferCharge() { if (!transferred) budget.release(amount); } } retained_charge{task.budget, retained};
    if (!task.budget.reserve({bytes})) { fail(env, "Evidence memory limit"); return nullptr; }
    struct NativeCharge { SharedBudget &budget; ByteCount amount; bool transferred{false};
      ~NativeCharge() { if (!transferred) budget.release(amount); } } native_charge{task.budget, {bytes}};
    Backend backend(env, callbacks, identity);
    if (env->ExceptionCheck()) return nullptr;
#ifndef NDEBUG
    const ByteCount diagnostic_bytes{debug_extension ? sizeof(std::array<jlong, 483>) * 3 : 0};
    if (!task.budget.reserve(diagnostic_bytes)) { fail(env, "Diagnostic memory limit"); return nullptr; }
    TransferCharge diagnostic_charge{task.budget, diagnostic_bytes};
    std::unique_ptr<std::array<jlong, 483>> diagnostic_wire;
    if (debug_extension) {
      diagnostic_wire = std::make_unique<std::array<jlong, 483>>();
      (*diagnostic_wire)[0] = 1;
      backend.candidate_wire = diagnostic_wire.get();
    }
#endif
    backend.evidence_range = {{begin}, {end}};
    backend.evidence.resize(static_cast<std::size_t>(bytes));
    // No allocation while unwinding: retain the already-budgeted native planes by move.
    struct ExceptionEvidence {
      TaskState &task; Backend &backend; NativeCharge &charge; bool completed{false};
      ~ExceptionEvidence() {
        if (completed) return;
        task.budget.release({static_cast<std::uint64_t>(task.interrupted_evidence.size())});
        task.interrupted_evidence = std::move(backend.evidence);
        task.interrupted_range = backend.evidence_range;
        charge.transferred = true;
      }
    } exception_evidence{task, backend, native_charge};
    if (task.probe_ran) for (std::uint32_t i = 0; i < task.probe.discrepancy_count; ++i) {
      const auto lba = task.probe.discrepancies[i].lba;
      if (lba.value >= begin && lba.value < end)
        backend.position_evidence({lba, true, false, RecoveryBasis::None});
    }
    ExtractionPolicy policy;
    policy.publication_policy = *publication;
    ExtractionSession session(identity, {{audio_begin}, {audio_end}}, policy, assessment,
      task.clock, handle->cancellation, task.budget);
    auto result = session.extract(backend, {{begin}, {end}}, backend, fast == JNI_TRUE);
    if (env->ExceptionCheck()) return nullptr;
    if (backend.evidence_invalid) { fail(env, "Invalid native position evidence"); return nullptr; }
    bool observed = false, local = false, qualified = false;
    const auto width = backend.evidence.size() / 4;
    for (std::size_t i = 0; i < width; ++i) {
      observed = observed || backend.evidence[i] != 0;
      local = local || backend.evidence[2 * width + i] != 0;
      qualified = qualified || backend.evidence[3 * width + i] != 0;
    }
    const auto basis = local ? RecoveryBasis::LocalObservations : qualified ? RecoveryBasis::QualifiedEpochs : RecoveryBasis::None;
    const auto consistency = result.termination != ReadError::None || !result.all_compared ? LocalConsistency::Unresolved :
      observed ? LocalConsistency::RecoveredByLocalConsensus : LocalConsistency::NoObservedDiscrepancy;
    const jlong metadata[]{2, policy_id, static_cast<jlong>(result.quality), static_cast<jlong>(result.termination),
      result.reads, result.recoveries, result.suspects.empty() ? -1 : static_cast<jlong>(result.suspects[0].reason),
      begin, end, result.all_compared ? 1 : 0, static_cast<jlong>(consistency), static_cast<jlong>(basis), 0,
      static_cast<jlong>(assessment.execution), assessment.method_version, static_cast<jlong>(assessment.suggested_strategy),
      static_cast<jlong>(result.cache_state)};
    auto type = env->FindClass("java/lang/Object");
    if (!type) return nullptr;
    auto output = env->NewObjectArray(debug_extension ? 3 : 2, type, nullptr); env->DeleteLocalRef(type);
    auto wire = env->NewLongArray(17);
    auto bitmap = env->NewByteArray(static_cast<jsize>(bytes));
    if (output && wire && bitmap) {
      env->SetLongArrayRegion(wire, 0, 17, metadata);
      env->SetByteArrayRegion(bitmap, 0, static_cast<jsize>(bytes), reinterpret_cast<const jbyte *>(backend.evidence.data()));
      env->SetObjectArrayElement(output, 0, wire); env->SetObjectArrayElement(output, 1, bitmap);
    }
#ifndef NDEBUG
    if (output && diagnostic_wire) {
      const auto length = static_cast<jsize>(3 + (*diagnostic_wire)[1] * 15);
      auto diagnostics = env->NewLongArray(length);
      if (diagnostics) {
        env->SetLongArrayRegion(diagnostics, 0, length, diagnostic_wire->data());
        env->SetObjectArrayElement(output, 2, diagnostics);
        env->DeleteLocalRef(diagnostics);
      }
    }
#endif
    if (wire) env->DeleteLocalRef(wire);
    if (bitmap) env->DeleteLocalRef(bitmap);
    if (env->ExceptionCheck() || !output) return nullptr;
#ifndef NDEBUG
    if (diagnostic_wire) {
      // Release native allocation now; retain Java/copy charges until task cleanup.
      task.budget.release({sizeof(std::array<jlong, 483>)});
      diagnostic_charge.amount.value -= sizeof(std::array<jlong, 483>);
      diagnostic_charge.transferred = true;
    }
#endif
    retained_charge.transferred = true;
    exception_evidence.completed = true;
    return output;
  } catch (...) { fail(env, "Native v2 extraction allocation/transport failure"); return nullptr; }
}

extern "C" JNIEXPORT jlongArray JNICALL
Java_org_open2352_player_rip_secure_NativeBridge_probeCache(
    JNIEnv *env, jobject, jlong id, jobject callbacks, jlongArray identity_wire,
    jintArray extents_wire) {
  auto handle = acquire(env, id);
  if (!handle || !callbacks || !identity_wire || !extents_wire ||
      env->GetArrayLength(identity_wire) != 4) { fail(env, "Invalid probe input"); return nullptr; }
  try {
    const auto length = env->GetArrayLength(extents_wire);
    if (length <= 0 || length > 297 || length % 3 != 0) { fail(env, "Invalid probe extents"); return nullptr; }
    jlong keys[4]{}; jint fields[297]{};
    env->GetLongArrayRegion(identity_wire, 0, 4, keys);
    env->GetIntArrayRegion(extents_wire, 0, length, fields);
    if (env->ExceptionCheck()) return nullptr;
    if (keys[0] < 0 || keys[1] < 0 || keys[2] < 0 || keys[3] <= 0) { fail(env, "Invalid session identity"); return nullptr; }
    DeviceIdentity identity{static_cast<std::uint64_t>(keys[0]), static_cast<std::uint64_t>(keys[1]),
      static_cast<std::uint64_t>(keys[2]), static_cast<std::uint64_t>(keys[3])};
    if (!handle->task) handle->task = std::make_unique<TaskState>();
    auto &task = *handle->task;
    if (task.probe_ran) { fail(env, "Probe already executed for job"); return nullptr; }
    task.probe_ran = true; task.identity = identity;
    std::array<ProbeAudioExtent, 99> extents{};
    for (jsize i = 0; i < length / 3; ++i) {
      if (fields[i*3+2] < 0) { fail(env, "Invalid track index"); return nullptr; }
      extents[static_cast<std::size_t>(i)] = {{{fields[i*3]}, {fields[i*3+1]}}, static_cast<std::uint32_t>(fields[i*3+2])};
    }
    Backend backend(env, callbacks, identity);
    if (env->ExceptionCheck()) return nullptr;
    task.probe = probe_cache(backend, identity, extents.data(), static_cast<std::size_t>(length / 3),
        task.budget, task.clock, handle->cancellation);
    if (env->ExceptionCheck()) return nullptr;
    const auto &p = task.probe;
    const auto &a = p.assessment;
    std::array<jlong, 163> output{};
    output[0]=1; output[1]=static_cast<jlong>(a.execution); output[2]=a.method_version;
    output[3]=static_cast<jlong>(a.termination); output[4]=static_cast<jlong>(a.consumed.elapsed_ms);
    output[5]=a.consumed.sectors.value; output[6]=a.consumed.commands;
    output[7]=a.clues.matching_pcm ? 1 : 0; output[8]=a.clues.skipped_targets;
    output[9]=static_cast<jlong>(a.suggested_strategy); output[10]=p.sample_count; output[11]=p.discrepancy_count;
    jsize cursor=12;
    for (std::uint32_t i=0; i<p.sample_count; ++i) {
      const auto &s=p.samples[i]; output[cursor++]=s.lba.value; output[cursor++]=s.track_index;
      output[cursor++]=s.workset_sectors; output[cursor++]=static_cast<jlong>(s.elapsed_ms);
      output[cursor++]=static_cast<jlong>(s.command_sequence); output[cursor++]=s.after_workset ? 1 : 0;
    }
    for (std::uint32_t i=0; i<p.discrepancy_count; ++i) { output[cursor++]=p.discrepancies[i].lba.value; output[cursor++]=p.discrepancies[i].track_index; }
    auto wire=env->NewLongArray(cursor);
    if (wire) env->SetLongArrayRegion(wire, 0, cursor, output.data());
    return wire;
  } catch (...) { fail(env, "Native cache probe exception"); return nullptr; }
}

extern "C" JNIEXPORT jlong JNICALL
Java_org_open2352_player_rip_secure_NativeBridge_createPlayback(
    JNIEnv *env, jobject, jint begin, jint end, jlong generation) {
  if (begin < 0 || end <= begin || generation < 0) {
    fail(env, "Invalid playback range");
    return 0;
  }
  try {
    auto handle = std::make_shared<Handle>();
    handle->playback = std::make_unique<PlaybackState>(
        AudioRange{{begin}, {end}},
        DeviceIdentity{0, 0, 0, static_cast<std::uint64_t>(generation)},
        handle->cancellation);
    std::lock_guard<std::mutex> lock(handles_mutex);
    if (next_handle == std::numeric_limits<jlong>::max()) {
      fail(env, "Handle limit");
      return 0;
    }
    const auto id = next_handle++;
    handles.emplace(id, std::move(handle));
    return id;
  } catch (...) {
    fail(env, "Playback allocation failed");
    return 0;
  }
}
// #region agent log (field diagnostics: session file path from DiagLog)
extern "C" JNIEXPORT void JNICALL
Java_org_open2352_player_rip_secure_NativeBridge_setDiagnosticFile(JNIEnv *env, jobject, jstring path) {
  if (!path) return;
  const char *chars = env->GetStringUTFChars(path, nullptr);
  if (!chars) return;
  {
    std::lock_guard<std::mutex> lock(diag_mutex);
    diag_path = chars;
  }
  env->ReleaseStringUTFChars(path, chars);
}
// #endregion
extern "C" JNIEXPORT void JNICALL
Java_org_open2352_player_rip_secure_NativeBridge_resetPlayback(JNIEnv *env,
                                                               jobject,
                                                               jlong id) {
  auto handle = acquire(env, id);
  if (!handle)
    return;
  if (!handle->playback) {
    fail(env, "Not a playback handle");
    return;
  }
  handle->playback->session.reset();
}
extern "C" JNIEXPORT jobjectArray JNICALL
Java_org_open2352_player_rip_secure_NativeBridge_readPlayback(
    JNIEnv *env, jobject, jlong id, jobject callbacks, jint begin, jint sectors,
    jint queued, jlong exhaustion) {
  auto handle = acquire(env, id);
  if (!handle)
    return nullptr;
  if (!handle->playback || !callbacks || begin < 0 || sectors <= 0 ||
      sectors > 16 || queued < 0 || queued > 300 ||
      static_cast<std::int64_t>(begin) + sectors >
          std::numeric_limits<jint>::max()) {
    fail(env, "Invalid playback read");
    return nullptr;
  }
  try {
    auto &state = *handle->playback;
    Backend backend(env, callbacks, state.identity);
    if (env->ExceptionCheck())
      return nullptr;
    auto result = state.session.read(
        backend,
        AudioRange{{begin}, {static_cast<std::int64_t>(begin) + sectors}},
        SectorCount{static_cast<std::uint32_t>(queued)},
        MonotonicDeadline{exhaustion});
    struct ChargeGuard {
      ReadResponse &response;
      SharedBudget &budget;
      ~ChargeGuard() { destroy_pcm(response, budget); }
    } guard{result.response, state.budget};
    // #region agent log (Open2352.Playback channel: near-end drift trace, H1/H2/H3)
    {
      const auto &d = result.diagnostic;
      const auto last = d.attempts == 0 ? 0u : d.attempts - 1;
      if (!result.paused && result.tail_shortfall_frames == 0 &&
          d.audio_end - d.payload_end <= 750)
        diag(ANDROID_LOG_INFO,
            "NEAR err=%d extra=%u payload=%lld..%lld audio_end=%lld request=%lld..%lld "
            "hdisp=%lld disp=%lld shift=%d bytes=%lld unverified=%d",
            static_cast<int>(result.response.error), result.additional_reads,
            static_cast<long long>(d.payload_begin), static_cast<long long>(d.payload_end),
            static_cast<long long>(d.audio_end), static_cast<long long>(d.request_begin),
            static_cast<long long>(d.request_end), static_cast<long long>(d.history_displacement),
            static_cast<long long>(d.attempt[last].displacement), d.attempt[last].shift_frames,
            static_cast<long long>(d.attempt[last].pcm_bytes), result.position_unverified ? 1 : 0);
    }
    // #endregion
    if (result.paused || result.tail_shortfall_frames != 0 || result.alignment_fallback ||
        result.additional_reads != 0) {
      // Temporary diagnostics for intermittent end-of-track Protocol pauses.
      const auto &d = result.diagnostic;
      diag(ANDROID_LOG_WARN,
          "%s err=%d extra=%u short=%u audio=%lld..%lld payload=%lld..%lld "
          "request=%lld..%lld history=%lld..%lld hdisp=%lld attempts=%u",
          result.paused ? "PAUSE" : result.alignment_fallback ? "UNVERIFIED"
              : result.tail_shortfall_frames != 0 ? "TAIL" : "RECOVERED",
          static_cast<int>(result.response.error),
          result.additional_reads, result.tail_shortfall_frames,
          static_cast<long long>(d.audio_begin), static_cast<long long>(d.audio_end),
          static_cast<long long>(d.payload_begin), static_cast<long long>(d.payload_end),
          static_cast<long long>(d.request_begin), static_cast<long long>(d.request_end),
          static_cast<long long>(d.history_begin), static_cast<long long>(d.history_end),
          static_cast<long long>(d.history_displacement), d.attempts);
      for (std::uint32_t i = 0; i < d.attempts && i < d.attempt.size(); ++i) {
        const auto &a = d.attempt[i];
        diag(ANDROID_LOG_WARN,
            "  #%u err=%d bytes=%lld aligned=%d acceptable=%d ambiguous=%d single=%d "
            "overlap_eq=%d diffs=%d silent=%d shift=%d disp=%lld mapped=%lld publish=%lld "
            "layout=%d req=%lld..%lld",
            i, a.error, static_cast<long long>(a.pcm_bytes), a.aligned, a.acceptable,
            a.ambiguous, a.single_sided, a.overlap_equal, a.differences,
            a.silent_candidate, a.shift_frames, static_cast<long long>(a.displacement),
            static_cast<long long>(a.mapped), static_cast<long long>(a.publish), a.layout,
            static_cast<long long>(a.request_begin), static_cast<long long>(a.request_end));
      }
    }
    if (env->ExceptionCheck())
      return nullptr;
    auto object_type = env->FindClass("java/lang/Object");
    if (!object_type)
      return nullptr;
    auto output = env->NewObjectArray(2, object_type, nullptr);
    env->DeleteLocalRef(object_type);
    if (!output)
      return nullptr;
    // Append-only playback metadata: legacy consumers retain fields 0..2.
    // Field 4: trailing frames omitted at the audio range end (pcm is shorter).
    auto metadata = env->NewLongArray(5);
    const jlong fields[]{static_cast<jlong>(result.response.error),
                         result.additional_reads, result.paused ? 1 : 0,
                         result.position_unverified ? 1 : 0,
                         static_cast<jlong>(result.tail_shortfall_frames)};
    if (metadata)
      env->SetLongArrayRegion(metadata, 0, 5, fields);
    if (env->ExceptionCheck() || !metadata) {
      env->DeleteLocalRef(output);
      return nullptr;
    }
    env->SetObjectArrayElement(output, 0, metadata);
    env->DeleteLocalRef(metadata);
    if (env->ExceptionCheck()) {
      env->DeleteLocalRef(output);
      return nullptr;
    }
    auto pcm =
        env->NewByteArray(static_cast<jsize>(result.response.pcm.size()));
    if (pcm && !result.response.pcm.empty())
      env->SetByteArrayRegion(
          pcm, 0, static_cast<jsize>(result.response.pcm.size()),
          reinterpret_cast<const jbyte *>(result.response.pcm.data()));
    if (!env->ExceptionCheck() && pcm)
      env->SetObjectArrayElement(output, 1, pcm);
    if (pcm)
      env->DeleteLocalRef(pcm);
    if (env->ExceptionCheck()) {
      env->DeleteLocalRef(output);
      return nullptr;
    }
    return output;
  } catch (...) {
    fail(env, "Playback JNI exception");
    return nullptr;
  }
}
