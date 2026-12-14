#include <android/log.h>
#include <dobby.h>
#include <fcntl.h>
#include <jni.h>
#include <sys/mman.h>
#include <sys/stat.h>
#include <unistd.h>

#include <cstdint>
#include <cstring>
#include <memory>
#include <string>
#include <string_view>
#include <unordered_set>
#include <vector>

#include "xdl.h"
#include "zygisk.hpp"

import lsplant;

#define LOG_TAG "KsuIconFix"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

namespace {

constexpr const char *kScopePath = "/data/adb/ksu_adaptive_icon/scope.txt";
constexpr const char *kConfigPath = "/data/adb/ksu_adaptive_icon/config.json";
constexpr const char *kDexPath = "/data/adb/modules/ksu_adaptive_icon/dex/hook.dex";

bool writeAll(int fd, const void *buf, size_t len) {
    const auto *p = static_cast<const uint8_t *>(buf);
    size_t sent = 0;
    while (sent < len) {
        ssize_t n = write(fd, p + sent, len - sent);
        if (n <= 0) return false;
        sent += static_cast<size_t>(n);
    }
    return true;
}

bool readAll(int fd, void *buf, size_t len) {
    auto *p = static_cast<uint8_t *>(buf);
    size_t got = 0;
    while (got < len) {
        ssize_t n = read(fd, p + got, len - got);
        if (n <= 0) return false;
        got += static_cast<size_t>(n);
    }
    return true;
}

bool writeBlob(int fd, const std::string &data) {
    uint32_t len = static_cast<uint32_t>(data.size());
    return writeAll(fd, &len, sizeof(len)) && (len == 0 || writeAll(fd, data.data(), len));
}

bool readBlob(int fd, std::string &out, uint32_t maxLen) {
    uint32_t len = 0;
    if (!readAll(fd, &len, sizeof(len)) || len > maxLen) return false;
    out.resize(len);
    return len == 0 || readAll(fd, out.data(), len);
}

std::string readFileString(const char *path) {
    int fd = open(path, O_RDONLY);
    if (fd < 0) return {};
    std::string out;
    char buf[4096];
    ssize_t n;
    while ((n = read(fd, buf, sizeof(buf))) > 0) {
        out.append(buf, static_cast<size_t>(n));
    }
    close(fd);
    return out;
}

std::unordered_set<std::string> loadScopeSet() {
    std::unordered_set<std::string> set;
    // Built-in core UI targets
    set.insert("com.google.android.apps.nexuslauncher");
    set.insert("com.android.launcher3");
    set.insert("com.android.systemui");
    set.insert("com.android.settings");

    std::string content = readFileString(kScopePath);
    size_t pos = 0;
    while (pos < content.size()) {
        size_t end = content.find('\n', pos);
        if (end == std::string::npos) end = content.size();
        std::string line = content.substr(pos, end - pos);
        pos = end + 1;
        while (!line.empty() && (line.back() == '\r' || line.back() == '\n' || line.back() == ' ' || line.back() == '\t')) {
            line.pop_back();
        }
        if (!line.empty() && line[0] != '#') {
            set.insert(line);
        }
    }
    return set;
}

// Root companion handler: runs as root in Zygisk's companion process on-demand.
void companionHandler(int fd) {
    uint8_t op = 0;
    if (!readAll(fd, &op, sizeof(op)) || op != 1) {
        return;
    }
    std::string procName;
    if (!readBlob(fd, procName, 512)) {
        return;
    }

    auto scopes = loadScopeSet();
    uint8_t inScope = scopes.count(procName) ? 1 : 0;
    if (!writeAll(fd, &inScope, sizeof(inScope))) {
        return;
    }
    if (!inScope) {
        return;
    }

    std::string dexBytes = readFileString(kDexPath);
    std::string cfgBytes = readFileString(kConfigPath);
    if (cfgBytes.empty()) {
        cfgBytes = "{}";
    }
    writeBlob(fd, dexBytes);
    writeBlob(fd, cfgBytes);
}

#define _uintval(p) reinterpret_cast<uintptr_t>(p)
#define _ptr(p) reinterpret_cast<void *>(p)
#define _align_up(x, n) (((x) + ((n) - 1)) & ~((n) - 1))
#define _align_down(x, n) ((x) & -(n))
#define _page_size static_cast<uintptr_t>(sysconf(_SC_PAGESIZE))
#define _page_align(n) _align_up(static_cast<uintptr_t>(n), _page_size)
#define _ptr_align(x) _ptr(_align_down(reinterpret_cast<uintptr_t>(x), _page_size))
#define _make_rwx(p, n)                                                                            \
    ::mprotect(_ptr_align(p),                                                                      \
               _page_align(_uintval(p) + n) != _page_align(_uintval(p))                            \
                   ? _page_align(n) + _page_size                                                   \
                   : _page_align(n),                                                               \
               PROT_READ | PROT_WRITE | PROT_EXEC)

void *InlineHooker(void *target, void *hooker) {
    _make_rwx(target, _page_size);
    void *origin = nullptr;
    if (DobbyHook(target, hooker, &origin) == RS_SUCCESS) {
        return origin;
    }
    return nullptr;
}

bool InlineUnhooker(void *func) {
    return DobbyDestroy(func) == RT_SUCCESS;
}

jobject JNICALL nativeHookMethod(JNIEnv *env, jclass, jobject target, jobject hooker, jobject callback) {
    return lsplant::Hook(env, target, hooker, callback);
}

bool initLSPlant(JNIEnv *env) {
    auto art = std::unique_ptr<void, decltype(&xdl_close)>{
        xdl_open("libart.so", XDL_DEFAULT), xdl_close
    };
    if (!art) {
        LOGE("xdl_open(libart.so) failed");
        return false;
    }

    lsplant::InitInfo info{
        .inline_hooker = InlineHooker,
        .inline_unhooker = InlineUnhooker,
        .art_symbol_resolver = [&](std::string_view symbol) -> void * {
            std::string sym(symbol);
            void *p = xdl_sym(art.get(), sym.c_str(), nullptr);
            if (!p) p = xdl_dsym(art.get(), sym.c_str(), nullptr);
            return p;
        },
        .art_symbol_prefix_resolver = [&](std::string_view symbol) -> void * {
            std::string sym(symbol);
            void *p = xdl_sym(art.get(), sym.c_str(), nullptr);
            if (!p) p = xdl_dsym_prefix(art.get(), sym.c_str(), nullptr);
            return p;
        },
    };
    bool ok = lsplant::Init(env, info);
    LOGI("lsplant::Init -> %s", ok ? "OK" : "FAILED");
    return ok;
}

void injectDexAndInit(JNIEnv *env, const std::string &procName, const std::string &dexBytes, const std::string &cfgJson) {
    if (dexBytes.empty()) {
        LOGE("Empty hook.dex, skipping injection");
        return;
    }
    if (!initLSPlant(env)) {
        return;
    }

    jclass clClass = env->FindClass("java/lang/ClassLoader");
    jmethodID getSystemCl = env->GetStaticMethodID(clClass, "getSystemClassLoader", "()Ljava/lang/ClassLoader;");
    jobject sysCl = env->CallStaticObjectMethod(clClass, getSystemCl);

    jbyteArray jDexArr = env->NewByteArray(static_cast<jsize>(dexBytes.size()));
    env->SetByteArrayRegion(jDexArr, 0, static_cast<jsize>(dexBytes.size()),
                            reinterpret_cast<const jbyte *>(dexBytes.data()));

    jclass bbClass = env->FindClass("java/nio/ByteBuffer");
    jmethodID wrapMid = env->GetStaticMethodID(bbClass, "wrap", "([B)Ljava/nio/ByteBuffer;");
    jobject byteBuf = env->CallStaticObjectMethod(bbClass, wrapMid, jDexArr);

    jclass dexClClass = env->FindClass("dalvik/system/InMemoryDexClassLoader");
    jmethodID dexClInit = env->GetMethodID(dexClClass, "<init>", "(Ljava/nio/ByteBuffer;Ljava/lang/ClassLoader;)V");
    jobject dexCl = env->NewObject(dexClClass, dexClInit, byteBuf, sysCl);
    if (env->ExceptionCheck() || !dexCl) {
        LOGE("Failed to create InMemoryDexClassLoader");
        env->ExceptionDescribe();
        env->ExceptionClear();
        return;
    }

    jmethodID loadClassMid = env->GetMethodID(clClass, "loadClass", "(Ljava/lang/String;)Ljava/lang/Class;");
    jstring entryName = env->NewStringUTF("io.ksu.iconfix.HookEntry");
    auto entryClass = static_cast<jclass>(env->CallObjectMethod(dexCl, loadClassMid, entryName));
    if (env->ExceptionCheck() || !entryClass) {
        LOGE("Failed to load io.ksu.iconfix.HookEntry");
        env->ExceptionDescribe();
        env->ExceptionClear();
        return;
    }

    JNINativeMethod methods[] = {
        {
            "nativeHookMethod",
            "(Ljava/lang/reflect/Method;Ljava/lang/Object;Ljava/lang/reflect/Method;)Ljava/lang/reflect/Method;",
            reinterpret_cast<void *>(nativeHookMethod)
        }
    };
    if (env->RegisterNatives(entryClass, methods, 1) != JNI_OK) {
        LOGE("RegisterNatives failed");
        env->ExceptionClear();
        return;
    }

    jmethodID initMid = env->GetStaticMethodID(entryClass, "init", "(Ljava/lang/String;Ljava/lang/String;)V");
    if (!initMid) {
        LOGE("HookEntry.init not found");
        return;
    }
    jstring jProc = env->NewStringUTF(procName.c_str());
    jstring jCfg = env->NewStringUTF(cfgJson.c_str());
    env->CallStaticVoidMethod(entryClass, initMid, jProc, jCfg);
    if (env->ExceptionCheck()) {
        LOGE("HookEntry.init threw exception");
        env->ExceptionDescribe();
        env->ExceptionClear();
    }
}

class KsuIconFixModule : public zygisk::ModuleBase {
public:
    void onLoad(zygisk::Api *api, JNIEnv *env) override {
        api_ = api;
        env_ = env;
    }

    void preAppSpecialize(zygisk::AppSpecializeArgs *args) override {
        if (!args || !args->nice_name) {
            api_->setOption(zygisk::DLCLOSE_MODULE_LIBRARY);
            return;
        }
        const char *rawName = env_->GetStringUTFChars(args->nice_name, nullptr);
        if (!rawName) {
            api_->setOption(zygisk::DLCLOSE_MODULE_LIBRARY);
            return;
        }
        processName_ = rawName;
        env_->ReleaseStringUTFChars(args->nice_name, rawName);

        int fd = api_->connectCompanion();
        if (fd < 0) {
            api_->setOption(zygisk::DLCLOSE_MODULE_LIBRARY);
            return;
        }

        uint8_t op = 1;
        uint8_t inScope = 0;
        bool ok = writeAll(fd, &op, sizeof(op))
                  && writeBlob(fd, processName_)
                  && readAll(fd, &inScope, sizeof(inScope));

        if (ok && inScope == 1) {
            ok = readBlob(fd, dexBytes_, 4 * 1024 * 1024)
                 && readBlob(fd, configJson_, 1024 * 1024);
            if (ok && !dexBytes_.empty()) {
                inScope_ = true;
            }
        }
        close(fd);

        if (!inScope_) {
            // Immediately unload from all non-target apps: 0 RAM, 0 CPU, 0 stealth footprint
            api_->setOption(zygisk::DLCLOSE_MODULE_LIBRARY);
        }
    }

    void postAppSpecialize(const zygisk::AppSpecializeArgs *) override {
        if (!inScope_) return;
        LOGI("Injecting KsuIconFix into %s (dex=%zu bytes)", processName_.c_str(), dexBytes_.size());
        injectDexAndInit(env_, processName_, dexBytes_, configJson_);
        // Free temporary buffers after loading into ART
        std::string().swap(dexBytes_);
        std::string().swap(configJson_);
    }

    void preServerSpecialize(zygisk::ServerSpecializeArgs *) override {
        // Never inject into system_server
        api_->setOption(zygisk::DLCLOSE_MODULE_LIBRARY);
    }

private:
    zygisk::Api *api_ = nullptr;
    JNIEnv *env_ = nullptr;
    bool inScope_ = false;
    std::string processName_;
    std::string dexBytes_;
    std::string configJson_;
};

} // namespace

REGISTER_ZYGISK_MODULE(KsuIconFixModule)
REGISTER_ZYGISK_COMPANION(companionHandler)
