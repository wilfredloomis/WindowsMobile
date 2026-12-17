using System;
using System.IO;
using System.Linq;
using System.Reflection.Metadata;
using System.Reflection.PortableExecutable;

if (args.Length != 2)
{
    Console.Error.WriteLine("Usage: IlFixture <compiled-fixture.dll> <body.il>");
    return 1;
}

// Decode the first-party assembly as a file; do not load it or invoke Counter.Next.
using var input = File.OpenRead(args[0]);
using var pe = new PEReader(input);
var metadata = pe.GetMetadataReader();
var type = metadata.TypeDefinitions.Select(handle => metadata.GetTypeDefinition(handle))
    .Single(def => metadata.GetString(def.Name) == "Counter");
var method = type.GetMethods().Select(handle => metadata.GetMethodDefinition(handle))
    .Single(def => metadata.GetString(def.Name) == "Next");
var body = pe.GetMethodBody(method.RelativeVirtualAddress);
if (!body.LocalSignature.IsNil || body.ExceptionRegions.Length != 0)
    throw new InvalidDataException("The counter fixture must have no locals or exception regions.");
var bytes = body.GetILBytes() ?? throw new InvalidDataException("No CIL body found.");
File.WriteAllBytes(args[1], bytes);
Console.WriteLine(Convert.ToHexString(bytes));
return 0;
