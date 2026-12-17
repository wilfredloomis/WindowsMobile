#include "lumiax/pe/assembly_metadata.h"
#include "lumiax/pe/pe_scanner.h"

#include <cstdio>
#include <string>
#include <vector>

#include "pe_fixture.h"

using lumiax::clr::AssemblyMetadata;
using lumiax::clr::MetadataStatus;

namespace {

int failures = 0;

#define CHECK(condition)                                          \
    do {                                                          \
        if (!(condition)) {                                       \
            std::printf("FAIL %s:%d: %s\n", __FILE__, __LINE__, #condition); \
            ++failures;                                           \
        }                                                         \
    } while (false)

const std::vector<std::string> kExpectedReferences = {"mscorlib", "System", "Microsoft.Phone"};

/** Runs the reader and checks the standard identity; returns the result for extra assertions. */
AssemblyMetadata expect_standard(const std::vector<uint8_t>& image) {
    const AssemblyMetadata metadata = lumiax::clr::read_assembly_metadata(image.data(), image.size());
    CHECK(metadata.status == MetadataStatus::Ok);
    if (metadata.status != MetadataStatus::Ok) {
        std::printf("      status %s: %s\n", lumiax::clr::to_string(metadata.status), metadata.detail);
        return metadata;
    }
    CHECK(metadata.detail == nullptr);
    CHECK(metadata.module_name == "App.dll");
    CHECK(metadata.assembly_name == "Contoso.App");
    CHECK(metadata.assembly_version == "1.2.3.0");
    CHECK(metadata.references.size() == kExpectedReferences.size());
    for (size_t i = 0; i < kExpectedReferences.size() && i < metadata.references.size(); ++i) {
        CHECK(metadata.references[i].name == kExpectedReferences[i]);
        CHECK(metadata.references[i].version == "4.0.0.0");
    }
    return metadata;
}

void test_reads_module_assembly_and_references() {
    expect_standard(lumiax::test::make_managed_image({}));
}

void test_skips_tables_that_precede_assembly_ref() {
    lumiax::test::MetadataOptions options;
    options.type_def_rows = 2;
    options.method_def_rows = 3;
    options.member_ref_rows = 1;
    options.custom_attribute_rows = 1;
    expect_standard(lumiax::test::make_managed_image(options));
}

void test_follows_wide_string_indexes() {
    lumiax::test::MetadataOptions options;
    options.wide_strings = true;
    options.type_def_rows = 2;
    expect_standard(lumiax::test::make_managed_image(options));
}

void test_follows_wide_coded_indexes() {
    // 70000 TypeDef rows push TypeDefOrRef and MemberRefParent indexes to four bytes.
    lumiax::test::MetadataOptions options;
    options.type_def_rows = 70000;
    expect_standard(lumiax::test::make_managed_image(options));
}

void test_image_without_references() {
    lumiax::test::MetadataOptions options;
    options.references = {};
    options.assembly_name = "Plain";

    const std::vector<uint8_t> image = lumiax::test::make_managed_image(options);
    const AssemblyMetadata metadata = lumiax::clr::read_assembly_metadata(image.data(), image.size());

    CHECK(metadata.status == MetadataStatus::Ok);
    CHECK(metadata.assembly_name == "Plain");
    CHECK(metadata.references.empty());
}

void test_native_image_is_not_managed() {
    const std::vector<uint8_t> image = lumiax::test::make_image({});

    const AssemblyMetadata metadata = lumiax::clr::read_assembly_metadata(image.data(), image.size());

    CHECK(metadata.status == MetadataStatus::NotManaged);
}

void test_every_clip_point_is_reported_not_crash() {
    const std::vector<uint8_t> image = lumiax::test::make_managed_image({});
    const size_t end = lumiax::test::metadata_end(image);
    for (size_t length = 0; length < image.size(); ++length) {
        const AssemblyMetadata metadata = lumiax::clr::read_assembly_metadata(image.data(), length);
        const MetadataStatus status = metadata.status;
        const bool acceptable =
            length < lumiax::test::kClrHeaderOffset ? status == MetadataStatus::Truncated
            : length < end                 ? (status == MetadataStatus::Truncated || status == MetadataStatus::Invalid)
                                                    : status == MetadataStatus::Ok;
        if (!acceptable) {
            std::printf("FAIL %s:%d: length %zu gave %s\n", __FILE__, __LINE__, length,
                        lumiax::clr::to_string(metadata.status));
            ++failures;
            return;
        }
    }
}

void test_row_counts_beyond_the_stream_are_truncated() {
    std::vector<uint8_t> image = lumiax::test::make_managed_image({});
    image.resize(lumiax::test::metadata_end(image) - 40);  // cuts into the AssemblyRef rows

    const AssemblyMetadata metadata = lumiax::clr::read_assembly_metadata(image.data(), image.size());

    CHECK(metadata.status == MetadataStatus::Truncated);
}

void test_corrupt_signature_is_invalid() {
    std::vector<uint8_t> image = lumiax::test::make_managed_image({});
    image[lumiax::test::kMetadataOffset] = 'X';

    const AssemblyMetadata metadata = lumiax::clr::read_assembly_metadata(image.data(), image.size());

    CHECK(metadata.status == MetadataStatus::Invalid);
}

void test_pe_header_scan_still_agrees() {
    const std::vector<uint8_t> image = lumiax::test::make_managed_image({});
    const lumiax::pe::ScanResult scan = lumiax::pe::scan(image.data(), image.size());

    CHECK(scan.status == lumiax::pe::Status::Ok);
    CHECK(scan.image.is_managed);
    CHECK(scan.image.il_only);
}

}  // namespace

int main() {
    test_reads_module_assembly_and_references();
    test_skips_tables_that_precede_assembly_ref();
    test_follows_wide_string_indexes();
    test_follows_wide_coded_indexes();
    test_image_without_references();
    test_native_image_is_not_managed();
    test_every_clip_point_is_reported_not_crash();
    test_row_counts_beyond_the_stream_are_truncated();
    test_corrupt_signature_is_invalid();
    test_pe_header_scan_still_agrees();
    if (failures != 0) {
        std::printf("assembly_metadata_test: %d check(s) failed\n", failures);
        return 1;
    }
    std::printf("assembly_metadata_test: all checks passed\n");
    return 0;
}
