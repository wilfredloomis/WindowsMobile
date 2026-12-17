#pragma once

#include <algorithm>
#include <cstdint>
#include <cstring>
#include <string>
#include <vector>

// Shared builders for synthetic PE images used by the engine tests.

namespace lumiax::test {

constexpr size_t kOptionalHeader = 0x58;
constexpr uint32_t kSectionRva = 0x1000;
constexpr size_t kSectionRaw = 0x400;
constexpr size_t kClrHeaderOffset = kSectionRaw;
constexpr size_t kMetadataOffset = kSectionRaw + 0x80;
constexpr size_t kMinImageSize = 0x1000;

inline void put16(std::vector<uint8_t>& image, size_t offset, uint16_t value) {
    image[offset] = static_cast<uint8_t>(value);
    image[offset + 1] = static_cast<uint8_t>(value >> 8);
}

inline void put32(std::vector<uint8_t>& image, size_t offset, uint32_t value) {
    for (int i = 0; i < 4; ++i) image[offset + static_cast<size_t>(i)] = static_cast<uint8_t>(value >> (8 * i));
}

struct PeOptions {
    uint16_t machine = 0x014c;
    bool is_dll = true;
    bool pe32_plus = false;
    bool managed = false;
    uint32_t cor_flags = 0;
    size_t image_size = 0x600;
};

/** Builds a minimal PE32 or PE32+ image with one section holding the CLR header when managed. */
inline std::vector<uint8_t> make_image(const PeOptions& options) {
    const size_t optional_size = options.pe32_plus ? 0xf0 : 0xe0;
    const size_t directory_base = kOptionalHeader + (options.pe32_plus ? 112 : 96);
    const size_t section_table = kOptionalHeader + optional_size;

    std::vector<uint8_t> image(options.image_size, 0);
    image[0] = 'M';
    image[1] = 'Z';
    put32(image, 0x3c, 0x40);
    put32(image, 0x40, 0x00004550);
    put16(image, 0x44, options.machine);
    put16(image, 0x46, 1);
    put16(image, 0x54, static_cast<uint16_t>(optional_size));
    put16(image, 0x56, static_cast<uint16_t>(options.is_dll ? 0x2100 : 0x0102));
    put16(image, kOptionalHeader, static_cast<uint16_t>(options.pe32_plus ? 0x20b : 0x10b));
    put32(image, kOptionalHeader + (options.pe32_plus ? 108 : 92), 16);
    std::memcpy(image.data() + section_table, ".text", 5);
    put32(image, section_table + 8, 0x1000);
    put32(image, section_table + 12, kSectionRva);
    put32(image, section_table + 16, 0x200);
    put32(image, section_table + 20, static_cast<uint32_t>(kSectionRaw));
    if (options.managed) {
        put32(image, directory_base + 14 * 8, kSectionRva);
        put32(image, directory_base + 14 * 8 + 4, 72);
        put32(image, kClrHeaderOffset, 72);
        put32(image, kClrHeaderOffset + 16, options.cor_flags);
    }
    return image;
}

struct MetadataOptions {
    std::string module_name = "App";
    std::string assembly_name = "Contoso.App";
    std::vector<std::string> references = {"mscorlib", "System", "Microsoft.Phone"};
    bool wide_strings = false;
    // Optional tables placed between Module and AssemblyRef to exercise row-size computation.
    uint32_t type_def_rows = 0;
    uint32_t method_def_rows = 0;
    uint32_t member_ref_rows = 0;
    uint32_t custom_attribute_rows = 0;
};

/**
 * Builds a managed image whose CLI metadata carries Module, Assembly and
 * AssemblyRef tables (version 4.0.0.0 references) plus optional empty tables.
 */
inline std::vector<uint8_t> make_managed_image(const MetadataOptions& options) {
    PeOptions pe;
    pe.managed = true;
    pe.cor_flags = 0x1;  // IL only
    pe.image_size = kMinImageSize;
    std::vector<uint8_t> image = make_image(pe);

    std::vector<uint8_t> strings(1, 0);  // heap index 0 is the empty string
    const auto add_string = [&strings](const std::string& text) {
        const uint32_t index = static_cast<uint32_t>(strings.size());
        strings.insert(strings.end(), text.begin(), text.end());
        strings.push_back(0);
        return index;
    };
    const uint32_t module_index = add_string(options.module_name + ".dll");
    const uint32_t assembly_index = add_string(options.assembly_name);
    std::vector<uint32_t> reference_indexes;
    for (const std::string& reference : options.references) reference_indexes.push_back(add_string(reference));

    const size_t string_width = options.wide_strings ? 4 : 2;
    const uint32_t largest = std::max({options.type_def_rows, options.method_def_rows, options.member_ref_rows,
                                       options.custom_attribute_rows});
    // Index widths follow ECMA-335 II.24.2.6 for the tables this fixture can emit.
    const size_t type_def_or_ref = options.type_def_rows >= (1u << 14) ? 4 : 2;
    const size_t member_ref_parent = std::max(options.type_def_rows, options.method_def_rows) >= (1u << 13) ? 4 : 2;
    const size_t custom_attribute_type =
        std::max(options.method_def_rows, options.member_ref_rows) >= (1u << 13) ? 4 : 2;
    const size_t has_custom_attribute = largest >= (1u << 11) ? 4 : 2;
    const size_t method_list = options.method_def_rows > 0xffff ? 4 : 2;

    std::vector<uint8_t> tables;
    const auto add8 = [&tables](uint8_t value) { tables.push_back(value); };
    const auto add16 = [&tables](uint16_t value) {
        tables.push_back(static_cast<uint8_t>(value));
        tables.push_back(static_cast<uint8_t>(value >> 8));
    };
    const auto add32 = [&add8](uint32_t value) {
        for (int i = 0; i < 4; ++i) add8(static_cast<uint8_t>(value >> (8 * i)));
    };
    const auto add_index = [&add16, &add32, string_width](uint32_t value) {
        if (string_width == 4) add32(value);
        else add16(static_cast<uint16_t>(value));
    };
    const auto pad = [&tables](size_t count) { tables.insert(tables.end(), count, 0); };

    add32(0);                                         // Reserved
    add8(2);                                          // MajorVersion
    add8(0);                                          // MinorVersion
    add8(static_cast<uint8_t>(options.wide_strings ? 0x01 : 0x00));  // HeapSizes
    add8(0);                                          // Reserved
    uint64_t valid = (uint64_t(1) << 0x00) | (uint64_t(1) << 0x20) | (uint64_t(1) << 0x23);
    if (options.type_def_rows != 0) valid |= uint64_t(1) << 0x02;
    if (options.method_def_rows != 0) valid |= uint64_t(1) << 0x06;
    if (options.member_ref_rows != 0) valid |= uint64_t(1) << 0x0a;
    if (options.custom_attribute_rows != 0) valid |= uint64_t(1) << 0x0c;
    add32(static_cast<uint32_t>(valid));
    add32(static_cast<uint32_t>(valid >> 32));
    add32(0);                                         // Sorted
    add32(0);
    add32(1);                                         // Module
    if (options.type_def_rows != 0) add32(options.type_def_rows);
    if (options.method_def_rows != 0) add32(options.method_def_rows);
    if (options.member_ref_rows != 0) add32(options.member_ref_rows);
    if (options.custom_attribute_rows != 0) add32(options.custom_attribute_rows);
    add32(1);                                         // Assembly
    add32(static_cast<uint32_t>(options.references.size()));

    // Module: Generation, Name, Mvid, EncId, EncBaseId
    add16(0);
    add_index(module_index);
    add16(1);
    add16(0);
    add16(0);
    // Empty rows of the optional tables.
    pad(static_cast<size_t>(options.type_def_rows) * (4 + 2 * string_width + type_def_or_ref + 2 + method_list));
    pad(static_cast<size_t>(options.method_def_rows) * (4 + 2 + 2 + string_width + 2 + 2));
    pad(static_cast<size_t>(options.member_ref_rows) * (member_ref_parent + string_width + 2));
    pad(static_cast<size_t>(options.custom_attribute_rows) * (has_custom_attribute + custom_attribute_type + 2));
    // Assembly: HashAlgId, version 1.2.3.0, Flags, PublicKey, Name, Culture
    add32(0x8004);
    add16(1);
    add16(2);
    add16(3);
    add16(0);
    add32(1);
    add16(1);
    add_index(assembly_index);
    add_index(0);
    for (uint32_t reference_index : reference_indexes) {
        // AssemblyRef: version 4.0.0.0, Flags, PublicKeyOrToken, Name, Culture, HashValue
        add16(4);
        add16(0);
        add16(0);
        add16(0);
        add32(0);
        add16(0x11);
        add_index(reference_index);
        add_index(0);
        add16(0x22);
    }

    // Metadata root: 24-byte header, two stream headers (32 bytes), string heap at 64, then the tables.
    const std::string version = "v4.0";
    const uint32_t strings_offset = 64;
    const uint32_t tables_offset = strings_offset + static_cast<uint32_t>((strings.size() + 3) & ~static_cast<size_t>(3));
    const uint32_t metadata_size = tables_offset + static_cast<uint32_t>(tables.size());
    const size_t total = kMetadataOffset + metadata_size;
    if (total > image.size()) image.resize(total);

    std::memcpy(image.data() + kMetadataOffset, "BSJB", 4);
    put16(image, kMetadataOffset + 4, 1);
    put16(image, kMetadataOffset + 6, 1);
    put32(image, kMetadataOffset + 12, static_cast<uint32_t>(version.size()));
    std::memcpy(image.data() + kMetadataOffset + 16, version.data(), version.size());
    put16(image, kMetadataOffset + 20, 0);  // Flags
    put16(image, kMetadataOffset + 22, 2);  // Streams
    const size_t header = kMetadataOffset + 24;
    put32(image, header, tables_offset);
    put32(image, header + 4, static_cast<uint32_t>(tables.size()));
    std::memcpy(image.data() + header + 8, "#~", 3);
    put32(image, header + 12, strings_offset);
    put32(image, header + 16, static_cast<uint32_t>(strings.size()));
    std::memcpy(image.data() + header + 20, "#Strings", 9);
    std::memcpy(image.data() + kMetadataOffset + strings_offset, strings.data(), strings.size());
    std::memcpy(image.data() + kMetadataOffset + tables_offset, tables.data(), tables.size());

    // CLR header: cb, runtime 2.5, metadata directory, CorFlags.
    put32(image, kClrHeaderOffset, 72);
    put16(image, kClrHeaderOffset + 4, 2);
    put16(image, kClrHeaderOffset + 6, 5);
    put32(image, kClrHeaderOffset + 8, kSectionRva + static_cast<uint32_t>(kMetadataOffset - kSectionRaw));
    put32(image, kClrHeaderOffset + 12, metadata_size);
    return image;
}

/** Offset just past the CLI metadata of an image built by make_managed_image(). */
inline size_t metadata_end(const std::vector<uint8_t>& image) {
    size_t size = 0;
    for (int i = 3; i >= 0; --i) size = (size << 8) | image[kClrHeaderOffset + 12 + static_cast<size_t>(i)];
    return kMetadataOffset + size;
}

}  // namespace lumiax::test
