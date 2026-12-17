#include "lumiax/pe/pe_scanner.h"

#include <algorithm>

namespace lumiax::pe {
namespace {

constexpr uint16_t kDosSignature = 0x5a4d;      // "MZ"
constexpr uint32_t kPeSignature = 0x00004550;   // "PE\0\0"
constexpr uint16_t kDllCharacteristic = 0x2000;
constexpr uint32_t kClrDirectoryIndex = 14;
constexpr uint32_t kCorFlagsIlOnly = 0x1;
constexpr uint32_t kCorFlags32BitRequired = 0x2;

constexpr size_t kDosHeaderSize = 64;
constexpr size_t kPeSignatureSize = 4;
constexpr size_t kCoffHeaderSize = 20;
constexpr size_t kOptionalHeaderPe32Size = 96;
constexpr size_t kOptionalHeaderPe32PlusSize = 112;
constexpr size_t kDataDirectorySize = 8;
constexpr size_t kClrHeaderFlagsOffset = 16;
constexpr size_t kClrHeaderMinSize = 20;
constexpr size_t kSectionHeaderSize = 40;

// Offsets inside the COFF header.
constexpr size_t kCoffMachine = 0;
constexpr size_t kCoffSections = 2;
constexpr size_t kCoffOptionalHeaderSize = 16;
constexpr size_t kCoffCharacteristics = 18;

// Offsets inside a section header.
constexpr size_t kSectionVirtualSize = 8;
constexpr size_t kSectionVirtualAddress = 12;
constexpr size_t kSectionRawSize = 16;
constexpr size_t kSectionRawPointer = 20;

struct Reader {
    const uint8_t* data;
    size_t size;

    bool ok(size_t offset, size_t length) const { return offset <= size && length <= size - offset; }

    uint8_t u8(size_t offset) const { return ok(offset, 1) ? data[offset] : 0; }

    uint16_t u16(size_t offset) const {
        if (!ok(offset, 2)) return 0;
        return static_cast<uint16_t>(data[offset] | (data[offset + 1] << 8));
    }

    uint32_t u32(size_t offset) const {
        if (!ok(offset, 4)) return 0;
        return static_cast<uint32_t>(data[offset]) | (static_cast<uint32_t>(data[offset + 1]) << 8) |
               (static_cast<uint32_t>(data[offset + 2]) << 16) | (static_cast<uint32_t>(data[offset + 3]) << 24);
    }
};

Machine to_machine(uint16_t value) {
    switch (value) {
        case static_cast<uint16_t>(Machine::X86):
            return Machine::X86;
        case static_cast<uint16_t>(Machine::Arm):
        case 0x01c2:
        case 0x01c4:
            return Machine::Arm;
        case static_cast<uint16_t>(Machine::Arm64):
            return Machine::Arm64;
        case static_cast<uint16_t>(Machine::X64):
            return Machine::X64;
        default:
            return Machine::Unknown;
    }
}

}  // namespace

namespace detail {

bool locate(const uint8_t* data, size_t size, Layout& layout) {
    const Reader reader{data, size};
    if (!reader.ok(0, kDosHeaderSize) || reader.u16(0) != kDosSignature) return false;
    const uint32_t pe_offset = reader.u32(0x3c);
    if (!reader.ok(pe_offset, kPeSignatureSize + kCoffHeaderSize) || reader.u32(pe_offset) != kPeSignature) return false;

    const size_t coff = pe_offset + kPeSignatureSize;
    Layout found;
    found.optional_header = coff + kCoffHeaderSize;
    found.optional_size = reader.u16(coff + kCoffOptionalHeaderSize);
    found.section_count = reader.u16(coff + kCoffSections);
    const uint16_t magic = reader.u16(found.optional_header);
    if (magic == 0x20b) {
        found.is_pe32_plus = true;
    } else if (magic != 0x10b) {
        return false;
    }
    const size_t minimum = found.is_pe32_plus ? kOptionalHeaderPe32PlusSize : kOptionalHeaderPe32Size;
    if (!reader.ok(found.optional_header, minimum)) return false;
    found.directory_count = reader.u32(found.optional_header + (found.is_pe32_plus ? 108 : 92));
    layout = found;
    return true;
}

bool rva_to_offset(const uint8_t* data, size_t size, const Layout& layout, uint32_t rva, uint32_t& offset) {
    const Reader reader{data, size};
    const size_t section_table = layout.optional_header + layout.optional_size;
    for (uint16_t i = 0; i < layout.section_count; ++i) {
        const size_t header = section_table + static_cast<size_t>(i) * kSectionHeaderSize;
        if (!reader.ok(header, kSectionHeaderSize)) return false;
        const uint32_t virtual_address = reader.u32(header + kSectionVirtualAddress);
        const uint32_t span = std::max(reader.u32(header + kSectionVirtualSize), reader.u32(header + kSectionRawSize));
        if (rva < virtual_address || rva - virtual_address >= span) continue;
        const uint32_t raw_pointer = reader.u32(header + kSectionRawPointer);
        const uint32_t delta = rva - virtual_address;
        if (delta >= span || raw_pointer > size || size - raw_pointer < delta) return false;
        offset = raw_pointer + delta;
        return true;
    }
    return false;
}

}  // namespace detail

ScanResult scan(const uint8_t* data, size_t size) {
    const Reader reader{data, size};
    if (!reader.ok(0, kDosHeaderSize)) return {Status::TooSmall, {}, "File is shorter than a DOS header"};
    if (reader.u16(0) != kDosSignature) return {Status::NotPe, {}, "Missing MZ signature"};

    const uint32_t pe_offset = reader.u32(0x3c);
    if (!reader.ok(pe_offset, kPeSignatureSize + kCoffHeaderSize)) {
        return {Status::Truncated, {}, "PE header lies outside the file"};
    }
    if (reader.u32(pe_offset) != kPeSignature) return {Status::NotPe, {}, "Missing PE signature"};

    ImageInfo image;
    const size_t coff = pe_offset + kPeSignatureSize;
    image.machine = to_machine(reader.u16(coff + kCoffMachine));
    image.sections = reader.u16(coff + kCoffSections);
    image.is_dll = (reader.u16(coff + kCoffCharacteristics) & kDllCharacteristic) != 0;

    detail::Layout layout;
    const size_t optional = coff + kCoffHeaderSize;
    if (!reader.ok(optional, kOptionalHeaderPe32Size)) {
        return {Status::Truncated, image, "Optional header is truncated"};
    }
    const uint16_t magic = reader.u16(optional);
    if (magic != 0x10b && magic != 0x20b) return {Status::Unsupported, image, "Unknown optional header magic"};
    if (!detail::locate(data, size, layout)) {
        return {Status::Truncated, image, "Optional header is truncated"};
    }
    image.is_pe32_plus = layout.is_pe32_plus;

    const size_t directories = layout.optional_header + (layout.is_pe32_plus ? kOptionalHeaderPe32PlusSize : kOptionalHeaderPe32Size);
    const size_t clr_directory = directories + kClrDirectoryIndex * kDataDirectorySize;
    if (layout.directory_count > kClrDirectoryIndex && !reader.ok(clr_directory, kDataDirectorySize)) {
        return {Status::Truncated, image, "Data directories are truncated"};
    }
    if (layout.directory_count > kClrDirectoryIndex) {
        const uint32_t rva = reader.u32(clr_directory);
        const uint32_t length = reader.u32(clr_directory + 4);
        if (rva != 0 && length != 0) {
            image.is_managed = true;
            uint32_t offset = 0;
            if (!detail::rva_to_offset(data, size, layout, rva, offset)) {
                return {Status::Truncated, image, "CLR header RVA is outside the file"};
            }
            if (!reader.ok(offset, kClrHeaderMinSize)) return {Status::Truncated, image, "CLR header is truncated"};
            const uint32_t flags = reader.u32(offset + kClrHeaderFlagsOffset);
            image.il_only = (flags & kCorFlagsIlOnly) != 0;
            image.requires_32_bit = (flags & kCorFlags32BitRequired) != 0;
        }
    }
    if (image.is_dll && !image.is_managed && image.sections > 0 && reader.u32(optional + 16) == 0) {
        const size_t section_table = layout.optional_header + layout.optional_size;
        if (reader.ok(section_table, static_cast<size_t>(image.sections) * kSectionHeaderSize)) {
            bool has_rsrc = false;
            bool has_code = false;
            for (uint16_t i = 0; i < image.sections; ++i) {
                const size_t sh = section_table + static_cast<size_t>(i) * kSectionHeaderSize;
                const uint32_t schars = reader.u32(sh + 36);
                const bool is_rsrc = data[sh] == '.' && (data[sh + 1] == 'r' || data[sh + 1] == 'R') &&
                                     (data[sh + 2] == 's' || data[sh + 2] == 'S') &&
                                     (data[sh + 3] == 'r' || data[sh + 3] == 'R') &&
                                     (data[sh + 4] == 'c' || data[sh + 4] == 'C') && data[sh + 5] == 0;
                const bool is_text = data[sh] == '.' && (data[sh + 1] == 't' || data[sh + 1] == 'T') &&
                                     (data[sh + 2] == 'e' || data[sh + 2] == 'E') &&
                                     (data[sh + 3] == 'x' || data[sh + 3] == 'X') &&
                                     (data[sh + 4] == 't' || data[sh + 4] == 'T') && data[sh + 5] == 0;
                if (is_rsrc) has_rsrc = true;
                if (is_text || (schars & 0x20000020u) != 0) has_code = true;
            }
            image.is_resource_only = has_rsrc && !has_code;
        }
    }
    return {Status::Ok, image, nullptr};
}

const char* to_string(Status status) {
    switch (status) {
        case Status::Ok:
            return "Ok";
        case Status::TooSmall:
            return "TooSmall";
        case Status::NotPe:
            return "NotPe";
        case Status::Truncated:
            return "Truncated";
        case Status::Unsupported:
            return "Unsupported";
    }
    return "Unknown";
}

const char* machine_name(Machine machine) {
    switch (machine) {
        case Machine::X86:
            return "x86";
        case Machine::Arm:
            return "ARM";
        case Machine::Arm64:
            return "ARM64";
        case Machine::X64:
            return "x64";
        case Machine::Unknown:
            break;
    }
    return "Unknown";
}

}  // namespace lumiax::pe
