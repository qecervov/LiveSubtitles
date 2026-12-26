#include <jni.h>
#include <atomic>
#include <memory>
#include <stdexcept>
#include <string>
#include <vector>
#include <algorithm>
#include <cctype>
#include "whisper.h"
#include "ctranslate2/translator.h"
#include "sentencepiece_processor.h"

struct Engine {
    whisper_context* whisper = nullptr;
    std::unique_ptr<ctranslate2::Translator> translator;
    sentencepiece::SentencePieceProcessor tokenizer;
    std::atomic<bool> cancelled{false};
    int threads = 4;
    ~Engine() { if (whisper) whisper_free(whisper); }
};

static std::string utf8(JNIEnv* env, jstring value) {
    const char* bytes = env->GetStringUTFChars(value, nullptr);
    std::string result(bytes);
    env->ReleaseStringUTFChars(value, bytes);
    return result;
}
static jstring java_string(JNIEnv* env, const std::string& value) {
    // Java's modified UTF-8 cannot represent all Whisper output. Decode real UTF-8.
    jbyteArray data = env->NewByteArray(static_cast<jsize>(value.size()));
    env->SetByteArrayRegion(data, 0, static_cast<jsize>(value.size()), reinterpret_cast<const jbyte*>(value.data()));
    jclass string_class = env->FindClass("java/lang/String");
    jmethodID constructor = env->GetMethodID(string_class, "<init>", "([BLjava/lang/String;)V");
    jstring encoding = env->NewStringUTF("UTF-8");
    auto result = static_cast<jstring>(env->NewObject(string_class, constructor, data, encoding));
    env->DeleteLocalRef(data); env->DeleteLocalRef(encoding); env->DeleteLocalRef(string_class);
    return result;
}
static void fail(JNIEnv* env, const char* message) {
    env->ThrowNew(env->FindClass("java/lang/IllegalStateException"), message);
}
static bool abort_inference(void* state) { return static_cast<Engine*>(state)->cancelled.load(); }
static void quiet_log(enum ggml_log_level, const char*, void*) {}

extern "C" JNIEXPORT jlong JNICALL Java_org_livesubtitles_android_NativeEngine_create(
    JNIEnv* env, jclass, jstring model, jstring translation, jstring spm, jint threads) {
    try {
        auto engine = std::make_unique<Engine>();
        engine->threads = std::clamp(static_cast<int>(threads), 1, 4);
        whisper_log_set(quiet_log, nullptr);
        auto params = whisper_context_default_params();
        params.use_gpu = false;
        engine->whisper = whisper_init_from_file_with_params(utf8(env, model).c_str(), params);
        if (!engine->whisper) throw std::runtime_error("Не удалось загрузить модель распознавания.");
        auto status = engine->tokenizer.Load(utf8(env, spm));
        if (!status.ok()) throw std::runtime_error("Не удалось загрузить токенизатор перевода.");
        ctranslate2::ReplicaPoolConfig config;
        config.num_threads_per_replica = engine->threads;
        config.max_queued_batches = 1;
        engine->translator = std::make_unique<ctranslate2::Translator>(utf8(env, translation),
            ctranslate2::Device::CPU, ctranslate2::ComputeType::INT8, std::vector<int>{0}, false, config);
        return reinterpret_cast<jlong>(engine.release());
    } catch (const std::exception&) { fail(env, "Не удалось загрузить локальные модели. Проверьте установку моделей и свободную память."); return 0; }
}

static std::vector<float> pcm_audio(JNIEnv* env, jshortArray samples) {
    jsize count = env->GetArrayLength(samples);
    if (count <= 0 || count > 16000 * 30) throw std::runtime_error("Invalid audio window");
    std::vector<jshort> input(count); env->GetShortArrayRegion(samples, 0, count, input.data());
    std::vector<float> audio(count);
    for (jsize i = 0; i < count; ++i) audio[i] = input[i] / 32768.0f;
    return audio;
}
static bool recognize_audio(Engine* engine, std::vector<float>& audio, const std::string& source, bool timed) {
    if (!engine || engine->cancelled.load()) return false;
    auto params = whisper_full_default_params(WHISPER_SAMPLING_GREEDY);
    params.n_threads = engine->threads; params.language = source.c_str();
    params.translate = source != "en" && source != "ru";
    // Context is supplied by overlapping audio, not unverified previous decoder output.
    params.no_context = true; params.no_timestamps = !timed; params.single_segment = !timed;
    params.token_timestamps = timed;
    params.print_realtime = params.print_progress = params.print_timestamps = params.print_special = false;
    params.temperature = 0; params.temperature_inc = 0;
    params.suppress_blank = true; params.suppress_nst = true;
    params.abort_callback = abort_inference; params.abort_callback_user_data = engine;
    if (whisper_full(engine->whisper, params, audio.data(), static_cast<int>(audio.size())) != 0) {
        if (engine->cancelled.load()) return false;
        throw std::runtime_error("Recognition failed");
    }
    return !engine->cancelled.load();
}
static std::string translate_text(Engine* engine, const std::string& text) {
    std::vector<std::string> tokens;
    if (!engine->tokenizer.Encode(text, &tokens).ok()) throw std::runtime_error("Tokenization failed");
    ctranslate2::TranslationOptions options;
    options.beam_size = 2; options.num_hypotheses = 1; options.max_decoding_length = 192;
    options.length_penalty = 0.2f; options.replace_unknowns = true;
    auto results = engine->translator->translate_batch({tokens}, options);
    std::string translated;
    if (!engine->tokenizer.Decode(results.at(0).hypotheses.at(0), &translated).ok()) throw std::runtime_error("Translation failed");
    return translated;
}
extern "C" JNIEXPORT jobjectArray JNICALL Java_org_livesubtitles_android_NativeEngine_process(
    JNIEnv* env, jclass, jlong handle, jshortArray samples, jstring language) {
    auto* engine = reinterpret_cast<Engine*>(handle);
    if (!engine || engine->cancelled.load()) return nullptr;
    try {
        auto audio = pcm_audio(env, samples); auto source = utf8(env, language);
        if (!recognize_audio(engine, audio, source, false)) return nullptr;
        std::string recognized;
        for (int i = 0; i < whisper_full_n_segments(engine->whisper); ++i)
            if (whisper_full_get_segment_no_speech_prob(engine->whisper, i) < .7f)
                recognized += whisper_full_get_segment_text(engine->whisper, i);
        if (recognized.find_first_not_of(" \r\n\t") == std::string::npos) return nullptr;
        std::string translated = source == "ru" ? recognized : translate_text(engine, recognized);
        if (engine->cancelled.load()) return nullptr;
        auto output = env->NewObjectArray(2, env->FindClass("java/lang/String"), nullptr);
        auto a = java_string(env, translated), b = java_string(env, recognized);
        env->SetObjectArrayElement(output, 0, a); env->SetObjectArrayElement(output, 1, b);
        env->DeleteLocalRef(a); env->DeleteLocalRef(b); return output;
    } catch (const std::exception&) { fail(env, "Ошибка локального распознавания или перевода."); return nullptr; }
}
extern "C" JNIEXPORT jstring JNICALL Java_org_livesubtitles_android_NativeEngine_translate(
    JNIEnv* env, jclass, jlong handle, jstring text) {
    auto* engine = reinterpret_cast<Engine*>(handle);
    if (!engine || engine->cancelled.load()) return nullptr;
    try { auto translated = translate_text(engine, utf8(env, text)); return engine->cancelled.load() ? nullptr : java_string(env, translated); }
    catch (const std::exception&) { fail(env, "Не удалось перевести фразу."); return nullptr; }
}
extern "C" JNIEXPORT jobjectArray JNICALL Java_org_livesubtitles_android_NativeEngine_recognize(
    JNIEnv* env, jclass, jlong handle, jshortArray samples) {
    auto* engine = reinterpret_cast<Engine*>(handle);
    if (!engine || engine->cancelled.load()) return nullptr;
    try {
        auto audio = pcm_audio(env, samples);
        if (!recognize_audio(engine, audio, "en", true)) return nullptr;
        struct Word { std::string text; int64_t start, end; };
        std::vector<Word> words;
        Word current{"", 0, 0};
        auto flush = [&]() { if (!current.text.empty()) words.push_back(current); current = {"",0,0}; };
        int64_t duration = static_cast<int64_t>(audio.size()) * 1000 / 16000;
        for (int s = 0; s < whisper_full_n_segments(engine->whisper); ++s) {
            if (whisper_full_get_segment_no_speech_prob(engine->whisper, s) >= .7f) continue;
            for (int t = 0; t < whisper_full_n_tokens(engine->whisper, s); ++t) {
                auto data = whisper_full_get_token_data(engine->whisper, s, t);
                if (data.id >= whisper_token_eot(engine->whisper)) continue;
                std::string token = whisper_full_get_token_text(engine->whisper, s, t);
                bool boundary = !token.empty() && std::isspace(static_cast<unsigned char>(token.front()));
                auto begin = token.find_first_not_of(" \r\n\t");
                if (begin == std::string::npos) continue;
                if (boundary) flush();
                auto start = std::clamp<int64_t>(10 * (data.t0 >= 0 ? data.t0 : whisper_full_get_segment_t0(engine->whisper,s)), 0, duration);
                auto end = std::clamp<int64_t>(10 * (data.t1 >= 0 ? data.t1 : whisper_full_get_segment_t1(engine->whisper,s)), start, duration);
                if (current.text.empty()) current.start = start;
                current.text += token.substr(begin); current.end = std::max(current.end, end);
            }
            flush();
        }
        jclass type = env->FindClass("org/livesubtitles/android/TimedWord");
        jmethodID constructor = env->GetMethodID(type,"<init>","(Ljava/lang/String;JJ)V");
        jobjectArray result = env->NewObjectArray(static_cast<jsize>(words.size()),type,nullptr);
        for (size_t i=0;i<words.size();++i) {
            auto text = java_string(env,words[i].text);
            auto word = env->NewObject(type,constructor,text,static_cast<jlong>(words[i].start),static_cast<jlong>(words[i].end));
            env->SetObjectArrayElement(result,static_cast<jsize>(i),word);
            env->DeleteLocalRef(text); env->DeleteLocalRef(word);
        }
        env->DeleteLocalRef(type); return result;
    } catch (const std::exception&) { fail(env,"Не удалось распознать фразу с таймкодами."); return nullptr; }
}
extern "C" JNIEXPORT jlong JNICALL Java_org_livesubtitles_android_NativeEngine_vadCreate(JNIEnv* env,jclass,jstring path) {
    whisper_log_set(quiet_log,nullptr);
    auto params=whisper_vad_default_context_params(); params.use_gpu=false;params.n_threads=1;
    auto* vad=whisper_vad_init_from_file_with_params(utf8(env,path).c_str(),params);
    if (!vad) fail(env,"Не удалось загрузить детектор речи.");
    return reinterpret_cast<jlong>(vad);
}
extern "C" JNIEXPORT jfloat JNICALL Java_org_livesubtitles_android_NativeEngine_voiceProbability(JNIEnv* env,jclass,jlong handle,jshortArray samples) {
    auto* vad=reinterpret_cast<whisper_vad_context*>(handle);
    if (!vad) return 0;
    try {
        auto audio=pcm_audio(env,samples);
        if (!whisper_vad_detect_speech(vad,audio.data(),static_cast<int>(audio.size()))) throw std::runtime_error("VAD failed");
        int n=whisper_vad_n_probs(vad); const float* probabilities=whisper_vad_probs(vad);
        float result=0;
        int begin=std::max(0,(static_cast<int>(audio.size())-3200)/512);
        for (int i=begin;i<n;++i) result=std::max(result,probabilities[i]);
        return result;
    } catch (const std::exception&) {fail(env,"Не удалось определить границы речи.");return 0;}
}
extern "C" JNIEXPORT void JNICALL Java_org_livesubtitles_android_NativeEngine_vadDestroy(JNIEnv*,jclass,jlong handle) {
    if (handle) whisper_vad_free(reinterpret_cast<whisper_vad_context*>(handle));
}

extern "C" JNIEXPORT void JNICALL Java_org_livesubtitles_android_NativeEngine_cancel(JNIEnv*, jclass, jlong handle) {
    if (handle) reinterpret_cast<Engine*>(handle)->cancelled.store(true);
}
extern "C" JNIEXPORT void JNICALL Java_org_livesubtitles_android_NativeEngine_destroy(JNIEnv*, jclass, jlong handle) {
    delete reinterpret_cast<Engine*>(handle);
}
