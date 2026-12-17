#include "lumiax/pe/assembly_metadata.h"

#include <algorithm>
#include <array>
#include <cstring>
#include <utility>

namespace lumiax::clr {
namespace {

using pe::detail::Layout;

constexpr uint32_t kMetadataSignature = 0x424a5342;  // "BSJB"
constexpr size_t kClrHeaderMinSize = 24;
constexpr size_t kClrHeaderMetadataOffset = 8;  // IMAGE_COR20_HEADER.MetaData
constexpr uint32_t kClrDirectoryIndex = 14;
constexpr size_t kDataDirectorySize = 8;

constexpr size_t kTableCount = 64;
constexpr uint8_t kLastSizedTable = 0x23;  // AssemblyRef; later tables only need row counts
constexpr uint8_t kModuleTable = 0x00;
constexpr uint8_t kAssemblyTable = 0x20;
constexpr uint8_t kAssemblyRefTable = 0x23;
constexpr size_t kTablesHeaderSize = 24;

// HeapSizes flags of the tables stream.
constexpr uint8_t kWideStrings = 0x01;
constexpr uint8_t kWideGuids = 0x02;
constexpr uint8_t kWideBlobs = 0x04;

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

enum class Kind : uint8_t { Fixed1, Fixed2, Fixed4, String, Guid, Blob, Table, Coded };

struct Column {
    Kind kind;
    uint8_t arg;  // table number or coded-index group
};

// Coded-index groups (ECMA-335 II.24.2.6); member tables are listed in tag order.
enum Coded : uint8_t {
    TypeDefOrRef,
    HasCustomAttribute,
    MemberRefParent,
    CustomAttributeType,
    ResolutionScope,
    HasConstant,
    HasFieldMarshal,
    HasDeclSecurity,
    HasSemantics,
    MethodDefOrRef,
    MemberForwarded,
    Implementation,
    kCodedCount,
};

constexpr uint8_t kNoTable = 0xff;
constexpr size_t kMaxGroupTables = 22;
constexpr size_t kMaxColumns = 9;

struct CodedGroup {
    uint8_t tag_bits;
    uint8_t count;
    uint8_t tables[kMaxGroupTables];
};

constexpr CodedGroup kCodedGroups[kCodedCount] = {
    {2, 3, {0x02, 0x01, 0x1b}},                         // TypeDefOrRef: TypeDef, TypeRef, TypeSpec
    {5, 22, {0x06, 0x04, 0x01, 0x02, 0x08, 0x09, 0x0a, 0x00, 0x0e, 0x17, 0x14, 0x11, 0x1a, 0x1b, 0x20, 0x23, 0x26, 0x27,
              0x28, 0x2a, 0x2c, 0x2b}},                                    // HasCustomAttribute
    {3, 5, {0x02, 0x01, 0x1a, 0x06, 0x1b}},             // MemberRefParent
    {3, 4, {kNoTable, kNoTable, 0x06, 0x0a}},           // CustomAttributeType: MethodDef, MemberRef
    {2, 4, {0x00, 0x1a, 0x23, 0x01}},                   // ResolutionScope: Module, ModuleRef, AssemblyRef, TypeRef
    {2, 3, {0x04, 0x08, 0x17}},                         // HasConstant: Field, Param, Property
    {1, 2, {0x04, 0x08}},                               // HasFieldMarshal: Field, Param
    {2, 3, {0x02, 0x06, 0x20}},                         // HasDeclSecurity: TypeDef, MethodDef, Assembly
    {1, 2, {0x14, 0x17}},                               // HasSemantics: Event, Property
    {1, 2, {0x06, 0x0a}},                               // MethodDefOrRef
    {1, 2, {0x04, 0x06}},                               // MemberForwarded: Field, MethodDef
    {2, 3, {0x26, 0x23, 0x27}},                         // Implementation: File, AssemblyRef, ExportedType
};

struct TableSchema {
    uint8_t count;
    Column columns[kMaxColumns];
};

constexpr Column f1() { return {Kind::Fixed1, 0}; }
constexpr Column f2() { return {Kind::Fixed2, 0}; }
constexpr Column f4() { return {Kind::Fixed4, 0}; }
constexpr Column str() { return {Kind::String, 0}; }
constexpr Column guid() { return {Kind::Guid, 0}; }
constexpr Column blob() { return {Kind::Blob, 0}; }
constexpr Column tab(uint8_t table) { return {Kind::Table, table}; }
constexpr Column coded(uint8_t group) { return {Kind::Coded, group}; }

// Row schemas of the tables up to AssemblyRef (ECMA-335 II.22). Pointer tables
// and edit-and-continue tables are obsolete; a file containing them is
// reported as invalid instead of being misread.
constexpr TableSchema kSchema[kLastSizedTable + 1] = {
    {5, {f2(), str(), guid(), guid(), guid()}},                                       // 00 Module
    {3, {coded(ResolutionScope), str(), str()}},                                      // 01 TypeRef
    {6, {f4(), str(), str(), coded(TypeDefOrRef), tab(0x04), tab(0x06)}},             // 02 TypeDef
    {0, {}},                                                                          // 03 FieldPtr
    {3, {f2(), str(), blob()}},                                                       // 04 Field
    {0, {}},                                                                          // 05 MethodPtr
    {6, {f4(), f2(), f2(), str(), blob(), tab(0x08)}},                                // 06 MethodDef
    {0, {}},                                                                          // 07 ParamPtr
    {3, {f2(), f2(), str()}},                                                         // 08 Param
    {2, {tab(0x02), coded(TypeDefOrRef)}},                                            // 09 InterfaceImpl
    {3, {coded(MemberRefParent), str(), blob()}},                                     // 0A MemberRef
    {4, {f1(), f1(), coded(HasConstant), blob()}},                                    // 0B Constant
    {3, {coded(HasCustomAttribute), coded(CustomAttributeType), blob()}},             // 0C CustomAttribute
    {2, {coded(HasFieldMarshal), blob()}},                                            // 0D FieldMarshal
    {3, {f2(), coded(HasDeclSecurity), blob()}},                                      // 0E DeclSecurity
    {3, {f2(), f4(), tab(0x02)}},                                                     // 0F ClassLayout
    {2, {f4(), tab(0x04)}},                                                           // 10 FieldLayout
    {1, {blob()}},                                                                    // 11 StandAloneSig
    {2, {tab(0x02), tab(0x14)}},                                                      // 12 EventMap
    {0, {}},                                                                          // 13 EventPtr
    {3, {f2(), str(), coded(TypeDefOrRef)}},                                          // 14 Event
    {2, {tab(0x02), tab(0x17)}},                                                      // 15 PropertyMap
    {0, {}},                                                                          // 16 PropertyPtr
    {3, {f2(), str(), blob()}},                                                       // 17 Property
    {3, {f2(), tab(0x06), coded(HasSemantics)}},                                      // 18 MethodSemantics
    {3, {tab(0x02), coded(MethodDefOrRef), coded(MethodDefOrRef)}},                   // 19 MethodImpl
    {1, {str()}},                                                                     // 1A ModuleRef
    {1, {blob()}},                                                                    // 1B TypeSpec
    {4, {f2(), coded(MemberForwarded), str(), tab(0x1a)}},                            // 1C ImplMap
    {2, {f4(), tab(0x04)}},                                                           // 1D FieldRVA
    {0, {}},                                                                          // 1E ENCLog
    {0, {}},                                                                          // 1F ENCMap
    {9, {f4(), f2(), f2(), f2(), f2(), f4(), blob(), str(), str()}},                  // 20 Assembly
    {1, {f4()}},                                                                      // 21 AssemblyProcessor
    {3, {f4(), f4(), f4()}},                                                          // 22 AssemblyOS
    {9, {f2(), f2(), f2(), f2(), f4(), blob(), str(), str(), blob()}},                // 23 AssemblyRef
};

/** Row counts and derived row sizes of one tables stream. */
struct Tables {
    std::array<uint32_t, kTableCount> rows{};
    std::array<uint64_t, kLastSizedTable + 1> row_size{};
    std::array<uint64_t, kLastSizedTable + 1> offset{};  // from the first row
    bool wide_strings = false;
    bool wide_guids = false;
    bool wide_blobs = false;
};

size_t column_size(const Column& column, const Tables& tables) {
    switch (column.kind) {
        case Kind::Fixed1:
            return 1;
        case Kind::Fixed2:
            return 2;
        case Kind::Fixed4:
            return 4;
        case Kind::String:
            return tables.wide_strings ? 4 : 2;
        case Kind::Guid:
            return tables.wide_guids ? 4 : 2;
        case Kind::Blob:
            return tables.wide_blobs ? 4 : 2;
        case Kind::Table:
            return tables.rows[column.arg] > 0xffff ? 4 : 2;
        case Kind::Coded: {
            const CodedGroup& group = kCodedGroups[column.arg];
            uint32_t largest = 0;
            for (size_t i = 0; i < group.count; ++i) {
                if (group.tables[i] != kNoTable) largest = std::max(largest, tables.rows[group.tables[i]]);
            }
            // An index is 4 bytes when the largest member table no longer fits below the tag bits.
            return largest >= (1u << (16 - group.tag_bits)) ? 4 : 2;
        }
    }
    return 0;
}

std::string version_string(uint16_t major, uint16_t minor, uint16_t build, uint16_t revision) {
    return std::to_string(major) + "." + std::to_string(minor) + "." + std::to_string(build) + "." +
           std::to_string(revision);
}

}  // namespace

AssemblyMetadata read_assembly_metadata(const uint8_t* data, size_t size) {
    const Reader reader{data, size};
    AssemblyMetadata result;

    Layout layout;
    if (!pe::detail::locate(data, size, layout)) {
        result.status = MetadataStatus::Truncated;
        result.detail = "PE headers are truncated";
        return result;
    }
    const size_t directories = layout.optional_header + (layout.is_pe32_plus ? 112 : 96);
    const size_t clr_directory = directories + kClrDirectoryIndex * kDataDirectorySize;
    const bool has_clr_directory = layout.directory_count > kClrDirectoryIndex;
    if (has_clr_directory && !reader.ok(clr_directory, kDataDirectorySize)) {
        result.status = MetadataStatus::Truncated;
        result.detail = "The data directories are truncated";
        return result;
    }
    const uint32_t clr_rva = has_clr_directory ? reader.u32(clr_directory) : 0;
    const uint32_t clr_size = has_clr_directory ? reader.u32(clr_directory + 4) : 0;
    if (clr_rva == 0 || clr_size == 0) {
        result.status = MetadataStatus::NotManaged;
        result.detail = "The image has no CLR header";
        return result;
    }
    uint32_t clr_offset = 0;
    if (!pe::detail::rva_to_offset(data, size, layout, clr_rva, clr_offset)) {
        result.status = MetadataStatus::Truncated;
        result.detail = "CLR header RVA is outside the file";
        return result;
    }
    if (!reader.ok(clr_offset, kClrHeaderMinSize)) {
        result.status = MetadataStatus::Truncated;
        result.detail = "CLR header is truncated";
        return result;
    }
    const uint32_t metadata_rva = reader.u32(clr_offset + kClrHeaderMetadataOffset);
    const uint32_t metadata_size = reader.u32(clr_offset + kClrHeaderMetadataOffset + 4);
    uint32_t root = 0;
    if (!pe::detail::rva_to_offset(data, size, layout, metadata_rva, root)) {
        result.status = MetadataStatus::Truncated;
        result.detail = "Metadata root RVA is outside the file";
        return result;
    }
    // The declared size is never trusted beyond the end of the image.
    const size_t metadata_end = metadata_size > size - root ? size : root + metadata_size;
    if (!reader.ok(root, 24) || metadata_end < root + 24) {
        result.status = MetadataStatus::Truncated;
        result.detail = "Metadata root is truncated";
        return result;
    }
    if (reader.u32(root) != kMetadataSignature) {
        result.status = MetadataStatus::Invalid;
        result.detail = "Metadata root signature is missing";
        return result;
    }
    const uint32_t version_length = reader.u32(root + 12);
    size_t cursor = root + 16;
    if (version_length > metadata_end - cursor || metadata_end - cursor - version_length < 4) {
        result.status = MetadataStatus::Truncated;
        result.detail = "Metadata root is truncated";
        return result;
    }
    const uint16_t stream_count = reader.u16(cursor + version_length + 2);
    cursor += version_length + 4;

    bool has_tables = false;
    bool has_strings = false;
    uint32_t tables_offset = 0;
    uint32_t strings_offset = 0;
    for (uint32_t stream = 0; stream < stream_count; ++stream) {
        if (!reader.ok(cursor, 8) || metadata_end - cursor < 8) {
            result.status = MetadataStatus::Truncated;
            result.detail = "Stream headers are truncated";
            return result;
        }
        const uint32_t offset = reader.u32(cursor);
        cursor += 8;
        const size_t name_start = cursor;
        while (cursor < metadata_end && reader.u8(cursor) != 0) ++cursor;
        if (cursor >= metadata_end) {
            result.status = MetadataStatus::Truncated;
            result.detail = "Stream headers are truncated";
            return result;
        }
        const std::string name(reinterpret_cast<const char*>(data + name_start), cursor - name_start);
        cursor = (cursor + 4) & ~static_cast<size_t>(3);  // skip the terminator, then pad to 4 bytes
        if (name == "#~" || name == "#-") {
            has_tables = true;
            tables_offset = offset;
        } else if (name == "#Strings") {
            has_strings = true;
            strings_offset = offset;
        }
    }
    if (!has_tables) {
        result.status = MetadataStatus::Invalid;
        result.detail = "The tables stream is missing";
        return result;
    }
    if (tables_offset > metadata_end - root) {
        result.status = MetadataStatus::Truncated;
        result.detail = "The tables stream lies outside the metadata";
        return result;
    }
    const size_t tables_stream = root + tables_offset;
    if (!reader.ok(tables_stream, kTablesHeaderSize) || metadata_end - tables_stream < kTablesHeaderSize) {
        result.status = MetadataStatus::Truncated;
        result.detail = "The tables stream is truncated";
        return result;
    }
    Tables tables;
    const uint8_t heap_sizes = reader.u8(tables_stream + 6);
    tables.wide_strings = (heap_sizes & kWideStrings) != 0;
    tables.wide_guids = (heap_sizes & kWideGuids) != 0;
    tables.wide_blobs = (heap_sizes & kWideBlobs) != 0;
    const uint64_t valid = static_cast<uint64_t>(reader.u32(tables_stream + 8)) |
                           (static_cast<uint64_t>(reader.u32(tables_stream + 12)) << 32);
    size_t rows_cursor = tables_stream + kTablesHeaderSize;
    for (size_t table = 0; table < kTableCount; ++table) {
        if ((valid & (uint64_t(1) << table)) == 0) continue;
        if (metadata_end - rows_cursor < 4) {
            result.status = MetadataStatus::Truncated;
            result.detail = "The tables stream is truncated";
            return result;
        }
        tables.rows[table] = reader.u32(rows_cursor);
        rows_cursor += 4;
    }
    const size_t first_row = rows_cursor;
    uint64_t rows_bytes = 0;
    for (size_t table = 0; table <= kLastSizedTable; ++table) {
        tables.offset[table] = rows_bytes;
        if (tables.rows[table] == 0) continue;
        if (kSchema[table].count == 0) {
            result.status = MetadataStatus::Invalid;
            result.detail = "The image contains obsolete metadata tables";
            return result;
        }
        uint64_t row_size = 0;
        for (size_t column = 0; column < kSchema[table].count; ++column) {
            row_size += column_size(kSchema[table].columns[column], tables);
        }
        tables.row_size[table] = row_size;
        rows_bytes += row_size * tables.rows[table];
    }
    if (rows_bytes > size - first_row || rows_bytes > metadata_end - first_row) {
        result.status = MetadataStatus::Truncated;
        result.detail = "The tables stream is shorter than its row counts claim";
        return result;
    }
    const size_t strings_base = has_strings ? root + strings_offset : 0;
    if (has_strings && (strings_offset > metadata_end - root || strings_base > metadata_end)) {
        result.status = MetadataStatus::Truncated;
        result.detail = "The string heap lies outside the metadata";
        return result;
    }

    // Reads a null-terminated UTF-8 string from the string heap; index 0 is the empty string.
    const auto read_string = [&](uint64_t index, std::string& out) {
        out.clear();
        if (index == 0) return true;
        if (!has_strings || index >= metadata_end - strings_base) return false;
        const size_t start = strings_base + static_cast<size_t>(index);
        size_t end = start;
        while (end < metadata_end && reader.u8(end) != 0) ++end;
        if (end >= metadata_end) return false;
        out.assign(reinterpret_cast<const char*>(data + start), end - start);
        return true;
    };
    const auto read_index = [&](size_t& position, const Column& column) {
        const size_t width = column_size(column, tables);
        const uint64_t value = width == 4 ? reader.u32(position) : reader.u16(position);
        position += width;
        return value;
    };
    const auto skip = [&](size_t& position, const Column& column) {
        position += column_size(column, tables);
    };
    const auto fail = [&](MetadataStatus status, const char* detail) {
        result.status = status;
        result.detail = detail;
        result.references.clear();
        return result;
    };

    if (tables.rows[kModuleTable] > 0) {
        size_t position = first_row + static_cast<size_t>(tables.offset[kModuleTable]);
        position += 2;  // Generation
        std::string name;
        if (!read_string(read_index(position, kSchema[kModuleTable].columns[1]), name)) {
            return fail(MetadataStatus::Invalid, "The module name points outside the string heap");
        }
        result.module_name = std::move(name);
    }
    if (tables.rows[kAssemblyTable] > 0) {
        const TableSchema& schema = kSchema[kAssemblyTable];
        size_t position = first_row + static_cast<size_t>(tables.offset[kAssemblyTable]);
        result.assembly_version = version_string(
            reader.u16(position + 4), reader.u16(position + 6), reader.u16(position + 8), reader.u16(position + 10));
        position += 16;
        skip(position, schema.columns[6]);  // PublicKey
        std::string name;
        if (!read_string(read_index(position, schema.columns[7]), name)) {
            return fail(MetadataStatus::Invalid, "The assembly name points outside the string heap");
        }
        result.assembly_name = std::move(name);
    }
    const TableSchema& reference_schema = kSchema[kAssemblyRefTable];
    for (uint32_t row = 0; row < tables.rows[kAssemblyRefTable]; ++row) {
        size_t position = first_row + static_cast<size_t>(tables.offset[kAssemblyRefTable]) +
                          row * tables.row_size[kAssemblyRefTable];
        AssemblyReference reference;
        reference.version = version_string(
            reader.u16(position), reader.u16(position + 2), reader.u16(position + 4), reader.u16(position + 6));
        position += 12;
        skip(position, reference_schema.columns[5]);  // PublicKeyOrToken
        if (!read_string(read_index(position, reference_schema.columns[6]), reference.name)) {
            return fail(MetadataStatus::Invalid, "An assembly reference points outside the string heap");
        }
        result.references.push_back(std::move(reference));
    }
    result.status = MetadataStatus::Ok;
    return result;
}

const char* to_string(MetadataStatus status) {
    switch (status) {
        case MetadataStatus::Ok:
            return "Ok";
        case MetadataStatus::NotManaged:
            return "NotManaged";
        case MetadataStatus::Truncated:
            return "Truncated";
        case MetadataStatus::Invalid:
            return "Invalid";
    }
    return "Unknown";
}

}  // namespace lumiax::clr
