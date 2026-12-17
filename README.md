# greenpack-java

[greenpack](https://github.com/glycerine/greenpack) for Java. greenpack is
msgpack2 in which every struct is a map whose keys carry the field name, a
stable field number (zid) and a type clue: `BankID_zid05_ary`. Fields can
be added over time without breaking old readers.

## Java 17+

The schema tells the codec which fields to write and how to interpret
them. For example, this Go declaration associates the field `Name` with
the wire key `Name_zid00_str` and a string value.

```go
package wire

type Hello struct {
    Name string `zid:"0"`
}
```

You can supply that table directly in Java with
`var codec = new greenpack.Greenpack("Hello 1 Name:Name_zid00_str:str");`.
The row gives the struct name, number of zids and a field entry in
`name:key:type` order.

To share the Go definition, save it as `wire.go` and generate the table
using the JDK. Run this command again when the schema changes.

```sh
java gen/Generate.java Wire wire.go >Wire.java
```

Use a qualified name such as `example.Wire` to emit a package declaration.
Compile the generated file alongside `src/greenpack/Greenpack.java`.
Use the resulting codec as follows.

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

The native generator reads one or more trusted Go source files from a
single package. It parses declarations without running Go. Supported fields match the Rust
and JavaScript ports, including unsigned integers, bool, string, binary,
fixed byte arrays, time.Time, time.Duration, nested structs, named types
slices and maps. Unsupported types such as pointers fail generation.

Strict decoding checks canonical forms, field order, Critical at zid 0,
unknown values and full consumption. Unknown fields are discarded, so
re-encoding with an older schema can lose fields. Lenient decoding accepts
one object and reports bytes consumed. Both modes reject malformed UTF-8
string values in the final record. Lenient mode also limits nesting and slice allocation.

## Maps and canonical encoding

Map fields are supported, including nested maps and maps in slices.
Keys may be strings, `byte`, or signed or unsigned integers of 8, 16,
32 or 64 bits. The ports treat `int` and `uint` as 64-bit keys.
Use explicit widths for portable schemas.

Use `Map<String, Long>` for a Go `map[string]uint64`. Integer keys use
`Long`, including the raw bits for unsigned 64-bit keys. Ordinary
`codec.encode("Table", value)` follows the map's iteration order.
Use `codec.encodeStrict("Table", value)` to sort keys for canonical output.

Strict mode requires a canonical representation at every nesting level.
String keys sort lexicographically by UTF-8 bytes and integer keys sort
numerically. Strict readers reject duplicate and out-of-order keys.
Lenient readers accept any order and keep the last value for a repeated
key. Empty map fields are omitted. Zero values inside maps are preserved.

For matching Go output, generate the Go codec with `greenpack -strict`.
Ordinary Go generation keeps native map iteration order and avoids sorting.

Run `make test` with gzip installed. The tests regenerate and compare the
schema files, check invalid declarations, run 365 map cases and exercise
32,034 inputs from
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
The five-language suite requires Go, Cargo, Java 17+, Swift 5.3+ and
Node.js for the JavaScript implementation only.

----------
Copyright (C) 2026 Jason E. Aten, Ph.D.

License: MIT (see the LICENSE file).
