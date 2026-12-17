#include "lumiax/pe/pe_scanner.h"

#include <cstdint>
#include <cstdio>
#include <cstring>
#include <vector>

using lumiax::pe::Machine;
using lumiax::pe::Status;

namespace {

constexpr size_t kOptionalHeader = 0x58;
constexpr uint32_t kSectionRva = 0x1000;
constexpr size_t kSectionRaw = 0x400;
constexpr size_t kImageSize = 0x600;

int failures = 0;

#define CHECK(condition)                                          \
    do {                                                          \
        if (!(condition)) {                                       \
            std::printf("FAIL %s:%d: %s\n", __FILE__, __LINE__, #condition); \
            ++failures;                                           \
        }                                                         \
    } while (false)

void put16(std::vector<uint8_t>& image, size_t offset, uint16_t value) {
    image[offset] = static_cast<uint8_t>(value);
    image[offset + 1] = static_cast<uint8_t>(value >> 8);
}

void put32(std::vector<uint8_t>& image, size_t offset, uint32_t value) {
    for (int i = 0; i < 4; ++i) image[offset + i] = static_cast<uint8_t>(value >> (8 * i));
}

// Builds a minimal PE32 or PE32+ image with one section holding the CLR header when [cor_flags] is set.
std::vector<uint8_t> make_image(uint16_t machine, bool is_dll, bool pe32_plus, bool managed, uint32_t cor_flags) {
    const size_t optional_size = pe32_plus ? 0xf0 : 0xe0;
    const size_t directory_base = kOptionalHeader + (pe32_plus ? 112 : 96);
    const size_t section_table = kOptionalHeader + optional_size;

    std::vector<uint8_t> image(kImageSize, 0);
    image[0] = 'M';
    image[1] = 'Z';
    put32(image, 0x3c, 0x40);
    put32(image, 0x40, 0x00004550);
    put16(image, 0x44, machine);
    put16(image, 0x46, 1);
    put16(image, 0x54, static_cast<uint16_t>(optional_size));
    put16(image, 0x56, static_cast<uint16_t>(is_dll ? 0x2100 : 0x0102));
    put16(image, kOptionalHeader, static_cast<uint16_t>(pe32_plus ? 0x20b : 0x10b));
    put32(image, kOptionalHeader + (pe32_plus ? 108 : 92), 16);
    std::memcpy(image.data() + section_table, ".text", 5);
    put32(image, section_table + 8, 0x1000);
    put32(image, section_table + 12, kSectionRva);
    put32(image, section_table + 16, 0x200);
    put32(image, section_table + 20, static_cast<uint32_t>(kSectionRaw));
    if (managed) {
        put32(image, directory_base + 14 * 8, kSectionRva);
        put32(image, directory_base + 14 * 8 + 4, 72);
        put32(image, kSectionRaw, 72);
        put32(image, kSectionRaw + 16, cor_flags);
    }
    return image;
}

void test_native_arm_dll() {
    auto image = make_image(0x01c0, true, false, false, 0);
    const auto result = lumiax::pe::scan(image.data(), image.size());
    CHECK(result.status == Status::Ok);
    CHECK(result.detail == nullptr);
    CHECK(result.image.machine == Machine::Arm);
    CHECK(result.image.is_dll);
    CHECK(!result.image.is_managed);
    CHECK(!result.image.is_resource_only);
    CHECK(!result.image.is_pe32_plus);
    CHECK(result.image.sections == 1);

    auto armnt = make_image(0x01c4, true, false, false, 0);
    const auto armnt_res = lumiax::pe::scan(armnt.data(), armnt.size());
    CHECK(armnt_res.status == Status::Ok);
    CHECK(armnt_res.image.machine == Machine::Arm);
}

void test_resource_only_dll() {
    auto image = make_image(0x014c, true, false, false, 0);
    const size_t section_table = kOptionalHeader + 0xe0;
    std::memset(image.data() + section_table, 0, 8);
    std::memcpy(image.data() + section_table, ".rsrc", 5);
    put32(image, section_table + 36, 0x40000040u);
    const auto result = lumiax::pe::scan(image.data(), image.size());
    CHECK(result.status == Status::Ok);
    CHECK(result.image.is_dll);
    CHECK(!result.image.is_managed);
    CHECK(result.image.is_resource_only);
}

void test_native_x64_executable() {
    auto image = make_image(0x8664, false, true, false, 0);
    const auto result = lumiax::pe::scan(image.data(), image.size());
    CHECK(result.status == Status::Ok);
    CHECK(result.image.machine == Machine::X64);
    CHECK(!result.image.is_dll);
    CHECK(result.image.is_pe32_plus);
}

void test_managed_il_only_is_any_cpu() {
    auto image = make_image(0x014c, true, false, true, 0x1);
    const auto result = lumiax::pe::scan(image.data(), image.size());
    CHECK(result.status == Status::Ok);
    CHECK(result.image.machine == Machine::X86);
    CHECK(result.image.is_managed);
    CHECK(result.image.il_only);
    CHECK(!result.image.requires_32_bit);
}

void test_managed_32_bit_required() {
    auto image = make_image(0x014c, true, false, true, 0x3);
    const auto result = lumiax::pe::scan(image.data(), image.size());
    CHECK(result.status == Status::Ok);
    CHECK(result.image.is_managed);
    CHECK(result.image.requires_32_bit);
}

void test_clipped_image_header_is_still_scanned() {
    auto image = make_image(0x01c0, true, false, false, 0);
    // Native images are large; the inspector passes only the head of the file.
    const auto result = lumiax::pe::scan(image.data(), 0x200);
    CHECK(result.status == Status::Ok);
    CHECK(result.image.machine == Machine::Arm);
}

void test_non_pe_input() {
    std::vector<uint8_t> text(100, 'x');
    const auto not_pe = lumiax::pe::scan(text.data(), text.size());
    CHECK(not_pe.status == Status::NotPe);

    const uint8_t tiny[] = {'M', 'Z'};
    CHECK(lumiax::pe::scan(tiny, sizeof(tiny)).status == Status::TooSmall);

    std::vector<uint8_t> empty;
    CHECK(lumiax::pe::scan(empty.data(), 0).status == Status::TooSmall);
}

void test_truncated_headers() {
    auto image = make_image(0x01c0, true, false, false, 0);
    const auto cut = lumiax::pe::scan(image.data(), 0x50);
    CHECK(cut.status == Status::Truncated);

    auto dangling = make_image(0x014c, true, false, true, 0x1);
    put32(dangling, kOptionalHeader + 96 + 14 * 8, 0x7ffffff0);
    const auto clr = lumiax::pe::scan(dangling.data(), dangling.size());
    CHECK(clr.status == Status::Truncated);
    CHECK(clr.image.is_managed);
}

void test_names() {
    CHECK(std::strcmp(lumiax::pe::machine_name(Machine::Arm), "ARM") == 0);
    CHECK(std::strcmp(lumiax::pe::to_string(Status::Ok), "Ok") == 0);
}

}  // namespace

int main() {
    test_native_arm_dll();
    test_resource_only_dll();
    test_native_x64_executable();
    test_managed_il_only_is_any_cpu();
    test_managed_32_bit_required();
    test_clipped_image_header_is_still_scanned();
    test_non_pe_input();
    test_truncated_headers();
    test_names();
    if (failures != 0) {
        std::printf("pe_scanner_test: %d check(s) failed\n", failures);
        return 1;
    }
    std::printf("pe_scanner_test: all checks passed\n");
    return 0;
}
