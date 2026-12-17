import {strict as assert} from "node:assert";
import {readFileSync} from "node:fs";
import {generate} from "../gen/emit.js";

const extension = process.argv[2];
for (const name of ["Gocompat", "Deleg3"]) {
  const generated = generate(name, [readFileSync("test/schemas/" + name.toLowerCase() + "/types.go", "utf8")]);
  assert.equal(generated, readFileSync("test/" + name + "." + extension, "utf8"));
}
function sample(fields) {
  return generate("Wire", ["package wire\ntype Item struct {\n" + fields + "\n}\n"]);
}
assert.match(sample("Children []Item"), /Children:Children__slc:\[\]@Item/);
assert.throws(() => sample("Child Item"), /recursive value type/);
assert.throws(() => sample("X int32"), /not supported/);
assert.throws(() => sample('X bool `zid:"1"`'), /start at 0/);
assert.throws(() => sample('X bool `msg:"a b"`'), /invalid wire key/);
assert.throws(() => sample('X bool `zid:"0"`\nY bool `zid:"0"`'), /duplicate/);
assert.throws(() => generate("Greenpack", ["package empty"]), /usage/);
