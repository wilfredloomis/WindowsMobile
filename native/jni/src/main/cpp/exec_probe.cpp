#include <jni.h>

#include <cstring>
#include <sys/mman.h>

namespace {

// arm64: mov w0, #42 ; ret
#if defined(__aarch64__)
bool execute_from_anonymous_memory() {
    const uint32_t code[] = {0x52800540, 0xd65f03c0};
    const size_t size = sizeof(code);
    void* memory = mmap(nullptr, size, PROT_READ | PROT_WRITE | PROT_EXEC, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
    if (memory == MAP_FAILED) return false;
    std::memcpy(memory, code, size);
    __builtin___clear_cache(static_cast<char*>(memory), static_cast<char*>(memory) + size);
    const int result = reinterpret_cast<int (*)()>(memory)();
    munmap(memory, size);
    return result == 42;
}
#else
bool execute_from_anonymous_memory() {
    return false;
}
#endif

}  // namespace

/**
 * Device capability probe for the Phase 5 decision: a JIT-based managed
 * runtime needs to execute code it writes into anonymous memory.
 */
extern "C" JNIEXPORT jboolean JNICALL
Java_org_lumiax_nativebridge_NativePe_canExecuteAllocatedMemory(JNIEnv*, jobject) {
    return execute_from_anonymous_memory() ? JNI_TRUE : JNI_FALSE;
}
