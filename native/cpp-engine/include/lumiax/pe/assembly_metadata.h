#pragma once

#include <cstddef>
#include <cstdint>
#include <string>
#include <vector>

#include "lumiax/pe/pe_scanner.h"

namespace lumiax::clr {

enum class MetadataStatus {
    Ok,
    NotManaged,
    Truncated,
    Invalid,
};

/** One row of the AssemblyRef table: an assembly this image was compiled against. */
struct AssemblyReference {
    std::string name;
    std::string version;
};

/** Identity and references read from the CLI metadata of a managed image (ECMA-335 II.24). */
struct AssemblyMetadata {
    MetadataStatus status = MetadataStatus::Invalid;
    /** Explanation unless [status] is Ok. */
    const char* detail = nullptr;
    /** Name from the first row of the Module table. */
    std::string module_name;
    /** Name from the first row of the Assembly table; empty for a netmodule. */
    std::string assembly_name;
    std::string assembly_version;
    /** AssemblyRef rows in file order. */
    std::vector<AssemblyReference> references;
};

/**
 * Reads the metadata root, the tables stream and the string heap of a managed
 * PE image. Every read is bounds-checked against the image length, so a clipped
 * file yields MetadataStatus::Truncated instead of out-of-range access.
 */
AssemblyMetadata read_assembly_metadata(const uint8_t* data, size_t size);

const char* to_string(MetadataStatus status);

}  // namespace lumiax::clr
