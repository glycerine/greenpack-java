# greenpack-java

[greenpack](https://github.com/glycerine/greenpack) for Java. greenpack is
msgpack2 in which every struct is a map whose keys carry the field name, a
stable field number (zid) and a type clue: `BankID_zid05_ary`. Fields can
be added over time without breaking old readers.

## Java 17+

Generate a schema with `node gen/generate.js Wire wire.go >Wire.java`.
Use a qualified name such as `example.Wire` to emit a package declaration.
Compile it alongside `src/greenpack/Greenpack.java`. The runtime uses
only the JDK. Given a Hello struct with an exported string field Name,
use the generated codec as follows.

```java
var codec = Wire.codec;
var hello = codec.zero("Hello");
hello.put("Name", "world");
byte[] bytes = codec.encode("Hello", hello);
var back = codec.decodeStrict("Hello", bytes);
var first = codec.decodeLenient("Hello", bytes);
```

Use Long for all integers (raw bits for uint64) and durations in nanoseconds,
Greenpack.Time for seconds and nanos, Boolean, String, byte[], List and
Map<String,Object>. Start with zero to populate every field. Decode failures
throw Greenpack.Failure with kind and offset.

## Schemas and compatibility

The generator uses Node.js 18+ and includes the Go lexer, parser and schema
model from greenpack-js under the same MIT license. Pass one or more files
from one Go package. Use trusted schemas. Supported fields match the Rust
and JavaScript ports, including unsigned integers, bool, string, binary,
fixed byte arrays, time.Time, time.Duration, nested structs, named types
and slices. Unsupported types such as pointers and maps fail generation.

Strict decoding checks canonical forms, field order, Critical at zid 0,
unknown values and full consumption. Unknown fields are discarded, so
re-encoding with an older schema can lose fields. Lenient decoding accepts
one object and reports bytes consumed. Both modes reject malformed UTF-8
string values in the final record. Lenient mode also limits nesting and slice allocation.

Run `make test` with Node.js and gzip installed. The tests include 32,034 inputs from
greenpack-rs/test_vectors/greenpack (Go, Rust and JavaScript), checking
bytes, lenient results and strict error kinds and offsets. To refresh
the combined fixture from a sibling checkout run
`sh test/vectors.sh | gzip -n >test/vectors.gz`. The generated test schemas
come from greenpack-js/_schemas/{gocompat,deleg3} with class names
Gocompat and Deleg3.

With all five repositories checked out as siblings, run
`bash ../greenpack-rs/compat/all-languages.sh` for the cross-language
suite. It regenerates Go reference data, checks the bundled fixtures,
runs each compatibility suite and compares a second seeded corpus.
This additionally requires Go, Cargo, Java 17+ and Swift 5.3+.
