import {readFileSync} from "node:fs";
import {generate} from "./emit.js";

const [target, ...paths] = process.argv.slice(2);
process.stdout.write(generate(target, paths.map(path => readFileSync(path, "utf8"))));
