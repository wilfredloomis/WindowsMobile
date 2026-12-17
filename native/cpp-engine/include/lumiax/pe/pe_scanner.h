#pragma once

#include <cstddef>
#include <cstdint>

namespace lumiax::pe {

/** PE/COFF machine types carried by Windows Phone packages. Values are the on-disk constants. */
enum class Machine : uint16_t {
    Unknown = 0x0,
    X86 = 0x014c,
    Arm = 0x01c0,
    Arm64 = 0xaa64,
    X64 = 0x8664,
};

enum class Status {
    Ok,
    TooSmall,
    NotPe,
    Truncated,
    Unsupported,
};

/** Facts read from the headers of one PE image. */
struct ImageInfo {
    Machine machine = Machine::Unknown;
    bool is_dll = false;
    bool is_managed = false;
    bool il_only = false;
    bool requires_32_bit = false;
    bool is_pe32_plus = false;
    bool is_resource_only = false;
    uint16_t sections = 0;
};

struct ScanResult {
    Status status = Status::NotPe;
    ImageInfo image;
    /** Explanation when [status] is not Ok, otherwise nullptr. */
    const char* detail = nullptr;
};

/**
 * Reads the DOS, COFF, optional and CLR headers of a PE image.
 * Only the leading part of the image is required; section RVAs are translated
 * with the section table, never by assuming a fixed layout.
 */
ScanResult scan(const uint8_t* data, size_t size);

const char* to_string(Status status);

const char* machine_name(Machine machine);

/** Header locations needed to follow RVAs into the image. */
namespace detail {

struct Layout {
    size_t optional_header = 0;
    size_t optional_size = 0;
    uint16_t section_count = 0;
    uint32_t directory_count = 0;
    bool is_pe32_plus = false;
};

/** Fills [layout] for a PE image whose DOS, COFF and optional headers are readable. */
bool locate(const uint8_t* data, size_t size, Layout& layout);

/** Translates an RVA to a file offset through the section table. */
bool rva_to_offset(const uint8_t* data, size_t size, const Layout& layout, uint32_t rva, uint32_t& offset);

}  // namespace detail
}  // namespace lumiax::pe
