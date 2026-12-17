#include <jni.h>

#include <string>

#include "lumiax/pe/assembly_metadata.h"
#include "lumiax/pe/pe_scanner.h"

namespace {

// Slots of the array returned to Kotlin; keep in sync with NativePeAnalyzer.
[[maybe_unused]] constexpr jint kSlotStatus = 0;
[[maybe_unused]] constexpr jint kSlotMachine = 1;
[[maybe_unused]] constexpr jint kSlotFlags = 2;
constexpr jint kResultSize = 3;

constexpr jint kStatusOk = 0;

constexpr jint kFlagIsDll = 1;
constexpr jint kFlagManaged = 2;
constexpr jint kFlagIlOnly = 4;
constexpr jint kFlagRequires32Bit = 8;
constexpr jint kFlagResourceOnly = 16;

jintArray pack(JNIEnv* env, const lumiax::pe::ScanResult& result) {
    const jint values[kResultSize] = {
        static_cast<jint>(result.status),
        static_cast<jint>(result.image.machine),
        static_cast<jint>((result.image.is_dll ? kFlagIsDll : 0) | (result.image.is_managed ? kFlagManaged : 0) |
                          (result.image.il_only ? kFlagIlOnly : 0) |
                          (result.image.requires_32_bit ? kFlagRequires32Bit : 0) |
                          (result.image.is_resource_only ? kFlagResourceOnly : 0)),
    };
    jintArray array = env->NewIntArray(kResultSize);
    if (array != nullptr) env->SetIntArrayRegion(array, 0, kResultSize, values);
    return array;
}

void throw_illegal_argument(JNIEnv* env, const char* message) {
    jclass type = env->FindClass("java/lang/IllegalArgumentException");
    if (type != nullptr) env->ThrowNew(type, message);
}

}  // namespace

extern "C" JNIEXPORT jintArray JNICALL
Java_org_lumiax_nativebridge_NativePe_scan(JNIEnv* env, jobject, jbyteArray data, jint offset, jint length) {
    if (data == nullptr || offset < 0 || length <= 0) {
        throw_illegal_argument(env, "data, offset and length must describe at least one byte");
        return nullptr;
    }
    if (static_cast<jlong>(offset) + length > env->GetArrayLength(data)) {
        throw_illegal_argument(env, "offset + length exceeds the array size");
        return nullptr;
    }
    const jbyte* bytes = env->GetByteArrayElements(data, nullptr);
    if (bytes == nullptr) return nullptr;  // An OutOfMemoryError is pending.

    const auto* begin = reinterpret_cast<const uint8_t*>(bytes + offset);
    const lumiax::pe::ScanResult result = lumiax::pe::scan(begin, static_cast<size_t>(length));
    env->ReleaseByteArrayElements(data, const_cast<jbyte*>(bytes), JNI_ABORT);
    return pack(env, result);
}

extern "C" JNIEXPORT jint JNICALL
Java_org_lumiax_nativebridge_NativePe_statusOk(JNIEnv*, jobject) {
    return kStatusOk;
}

// Returns [status, detail when the status is not Ok, references as "name|version"...].
extern "C" JNIEXPORT jobjectArray JNICALL
Java_org_lumiax_nativebridge_NativePe_assemblyReferences(JNIEnv* env, jobject, jbyteArray data, jint offset, jint length) {
    if (data == nullptr || offset < 0 || length <= 0) {
        throw_illegal_argument(env, "data, offset and length must describe at least one byte");
        return nullptr;
    }
    if (static_cast<jlong>(offset) + length > env->GetArrayLength(data)) {
        throw_illegal_argument(env, "offset + length exceeds the array size");
        return nullptr;
    }
    const jbyte* bytes = env->GetByteArrayElements(data, nullptr);
    if (bytes == nullptr) return nullptr;  // An OutOfMemoryError is pending.

    const auto* begin = reinterpret_cast<const uint8_t*>(bytes + offset);
    const lumiax::clr::AssemblyMetadata metadata = lumiax::clr::read_assembly_metadata(begin, static_cast<size_t>(length));
    env->ReleaseByteArrayElements(data, const_cast<jbyte*>(bytes), JNI_ABORT);

    const bool ok = metadata.status == lumiax::clr::MetadataStatus::Ok;
    const jsize count = 1 + (ok ? static_cast<jsize>(metadata.references.size()) : 1);
    jobjectArray result = env->NewObjectArray(count, env->FindClass("java/lang/String"), nullptr);
    if (result == nullptr) return nullptr;  // An exception is pending.
    const auto set = [env, result](jsize index, const std::string& text) {
        jstring value = env->NewStringUTF(text.c_str());
        if (value != nullptr) env->SetObjectArrayElement(result, index, value);
    };
    set(0, lumiax::clr::to_string(metadata.status));
    if (!ok) {
        set(1, metadata.detail != nullptr ? metadata.detail : "");
        return result;
    }
    for (size_t i = 0; i < metadata.references.size(); ++i) {
        const lumiax::clr::AssemblyReference& reference = metadata.references[i];
        set(static_cast<jsize>(i) + 1, reference.name + "|" + reference.version);
    }
    return result;
}
