// Resolves parsed Go declarations into greenpack structs: field types, keys
// and zids, by the rules Go greenpack applies. A port of greenpack-rs's
// greenpack-gen/src/model.rs; the error messages are the same.
//
// Ty: {k: "uint", bits, clue} | {k: "bool"} | {k: "str"} | {k: "bin"}
// | {k: "bytes", n} | {k: "time"} | {k: "dur"} | {k: "struct", name}
// | {k: "slice", e} | {k: "named", name, u} | {k: "skip"}.

import { I128_MAX, I128_MIN } from "./lexer.js";

/** Most fields a struct may have. */
export const MAX_FIELDS = 256;

const CLUES = { bool: "boo", str: "str", bin: "bin", bytes: "ary", time: "tim", dur: "dur", slice: "slc" };

/** The key clue greenpack gives a field of type ty. */
export function clue(ty) {
  if (ty.k === "uint") return ty.clue;
  return CLUES[ty.k] ?? "rct"; // struct, named, skip
}

/** ty with named types replaced by their underlying types. */
export function underlying(ty) {
  return ty.k === "named" ? underlying(ty.u) : ty;
}

const exported = (name) => {
  const c = [...name][0];
  return c !== undefined && c !== c.toLowerCase() && c === c.toUpperCase();
};

/** Go's reflect.StructTag.Get. */
export function tagGet(tag, key) {
  let t = tag;
  for (;;) {
    t = t.replace(/^ +/, "");
    if (t === "") return null;
    const colon = t.indexOf(":");
    if (colon < 0) return null;
    const name = t.slice(0, colon);
    if (name === "" || name.includes(" ") || name.includes('"') || t[colon + 1] !== '"') return null;
    const rest = t.slice(colon + 2);
    let end = -1;
    for (let i = 0; i < rest.length; ) {
      if (rest[i] === "\\") i += 2;
      else if (rest[i] === '"') {
        end = i;
        break;
      } else i++;
    }
    if (end < 0) return null;
    if (name === key) return rest.slice(0, end).replaceAll('\\"', '"').replaceAll("\\\\", "\\");
    t = rest.slice(end + 1);
  }
}

/** Builds the schema from the parsed files of one package. */
export function build(files) {
  const ctx = new Ctx();
  const schema = { package: "", named: [], structs: [], consts: [] };
  for (const f of files) {
    if (schema.package === "") schema.package = f.package;
    else if (schema.package !== f.package) {
      throw new Error(`files of different packages: ${schema.package} and ${f.package}`);
    }
    for (const t of f.types) {
      if (ctx.types.has(t.name)) throw new Error(`type ${t.name} declared twice`);
      ctx.types.set(t.name, t);
    }
    for (const c of f.consts) if (c.name !== "_") ctx.consts.set(c.name, c);
    for (const [local, path] of f.imports) if (path === "time") ctx.timePkg.add(local);
  }
  for (const f of files) {
    for (const t of f.types) {
      if (!exported(t.name) || t.generic || t.alias) continue;
      if (t.ty.k === "struct") {
        schema.structs.push(ctx.strukt(t.name, t.ty.fields));
      } else {
        // Exported named types are emitted when encodable; others are left out.
        try {
          schema.named.push({ name: t.name, ty: ctx.resolve(t.ty, t.name, 0) });
        } catch {
          /* not encodable */
        }
      }
    }
    for (const c of f.consts) {
      if (!exported(c.name) || c.ty === null) continue;
      let ty;
      try {
        ty = underlying(ctx.resolve(c.ty, c.name, 0));
      } catch {
        continue;
      }
      if (ty.k !== "uint") continue;
      const v = ctx.evalConst(c.name, 0);
      if (v !== null && v >= 0n && (ty.bits === 64 || v < 1n << BigInt(ty.bits)) && v <= 0xffffffffffffffffn) {
        schema.consts.push({ name: c.name, bits: ty.bits, value: v });
      }
    }
  }
  return schema;
}

class Ctx {
  constructor() {
    this.types = new Map();
    this.consts = new Map();
    this.timePkg = new Set();
  }

  strukt(name, decls) {
    const fields = []; // [entry, field]; entry: {zid: number} | "nozid" | "excluded"
    for (const d of decls) {
      const at = (f) => `${name}.${f} (line ${d.line})`;
      if (d.names.length === 0) throw new Error(`${at("<embedded>")}: embedded fields are not supported`);
      const tag = d.tag ?? "";
      const msg = tagGet(tag, "msg") ?? "";
      const parts = msg.split(",");
      const rename = parts[0].trim();
      const excluded = () => {
        for (const n of d.names.filter(exported)) fields.push(["excluded", { goName: n, key: "", ty: { k: "skip" } }]);
      };
      if (rename === "-") {
        excluded();
        continue;
      }
      // deprecated, as msg:",deprecated" or deprecated:"true", is accepted
      // and changes nothing, as in Go greenpack (where it is only schema
      // metadata). Retiring a field is its type struct{}.
      for (const opt of parts.slice(1)) {
        const o = opt.trim();
        if (o !== "" && o !== "omitempty" && o !== "deprecated") {
          throw new Error(`${at(d.names[0])}: msg tag option ${JSON.stringify(o)} is not supported`);
        }
      }
      let zid = null;
      const z0 = tagGet(tag, "zid");
      if (z0 !== null) {
        const z = z0.trim();
        if (z.startsWith("-")) {
          excluded();
          continue;
        }
        if (!/^\+?[0-9]+$/.test(z) || BigInt(z) > (1n << 63n) - 1n) {
          throw new Error(`${at(d.names[0])}: bad zid ${JSON.stringify(z)}`);
        }
        if (d.names.length > 1) {
          throw new Error(`${at(d.names[0])}: one zid on several fields; give each field its own line and zid`);
        }
        zid = Number(BigInt(z));
      }
      for (const n of d.names) {
        if (!exported(n)) continue;
        const ty = d.ty.k === "struct" && d.ty.fields.length === 0 ? { k: "skip" } : this.resolve(d.ty, at(n), 0);
        fields.push([zid === null ? "nozid" : { zid }, { goName: n, key: rename === "" ? n : rename, ty }]);
      }
    }
    const hasZids = fields.some(([e]) => typeof e === "object");
    let numZids = 0;
    let table = fields;
    if (hasZids) {
      const zf = fields.filter(([e]) => e !== "excluded");
      const ex = fields.filter(([e]) => e === "excluded");
      // A stable sort by zid; fields without one sort first (key -1).
      zf.sort((a, b) => (typeof a[0] === "object" ? a[0].zid : -1) - (typeof b[0] === "object" ? b[0].zid : -1));
      zf.forEach(([e, f], i) => {
        if (typeof e !== "object") {
          throw new Error(`${name}: field ${f.goName} has no zid; either every field has one or none does`);
        }
        if (e.zid === i) return;
        if (i === 0) throw new Error(`${name}: zids must start at 0; lowest is ${e.zid} on ${f.goName}`);
        throw new Error(`${name}: gap or duplicate in zids (saw ${e.zid}, expected ${i}) near ${f.goName}`);
      });
      numZids = zf.length;
      table = [...zf, ...ex];
    }
    if (table.length > MAX_FIELDS) throw new Error(`${name}: more than ${MAX_FIELDS} fields`);
    return {
      name,
      hasZids,
      numZids,
      fields: table.map(([e, f]) => {
        let key;
        if (f.ty.k === "skip") key = "";
        else if (typeof e === "object") key = `${f.key}_zid${String(e.zid).padStart(2, "0")}_${clue(f.ty)}`;
        else key = `${f.key}__${clue(f.ty)}`;
        return { goName: f.goName, key, ty: f.ty };
      }),
    };
  }

  resolve(t, at, depth) {
    if (depth > 32) throw new Error(`${at}: type definitions nest too deeply (a cycle?)`);
    const unsupported = (what) => new Error(`${at}: ${what} is not supported by greenpack-rs (see PLAN.md §2)`);
    switch (t.k) {
      case "name": {
        const n = t.n;
        switch (n) {
          case "uint8":
            return { k: "uint", bits: 8, clue: "u08" };
          case "byte":
            return { k: "uint", bits: 8, clue: "byt" };
          case "uint16":
            return { k: "uint", bits: 16, clue: "u16" };
          case "uint32":
            return { k: "uint", bits: 32, clue: "u32" };
          case "uint64":
            return { k: "uint", bits: 64, clue: "u64" };
          case "bool":
            return { k: "bool" };
          case "string":
            return { k: "str" };
          case "int":
          case "int8":
          case "int16":
          case "int32":
          case "int64":
          case "rune":
          case "uint":
          case "uintptr":
          case "float32":
          case "float64":
          case "complex64":
          case "complex128":
          case "any":
          case "error":
            throw unsupported(`type ${n}`);
        }
        const spec = this.types.get(n);
        if (spec === undefined) throw new Error(`${at}: unknown type ${n} (not declared in the schema)`);
        if (spec.generic) throw unsupported("a generic type");
        if (spec.alias) throw unsupported(`type alias ${n}`);
        if (spec.ty.k === "struct") {
          if (spec.ty.fields.length === 0) return { k: "skip" };
          if (!exported(n)) throw unsupported(`unexported struct type ${n}`);
          return { k: "struct", name: n };
        }
        return { k: "named", name: n, u: this.resolve(spec.ty, at, depth + 1) };
      }
      case "qual":
        if (this.timePkg.has(t.p) && t.n === "Time") return { k: "time" };
        if (this.timePkg.has(t.p) && t.n === "Duration") return { k: "dur" };
        throw unsupported(`type ${t.p}.${t.n}`);
      case "slice": {
        const e = t.e;
        if (e.k === "name" && e.n === "byte") return { k: "bin" };
        if (e.k === "name" && e.n === "uint8") {
          throw unsupported("[]uint8 (greenpack writes it as an array of integers; use []byte)");
        }
        const r = this.resolve(e, at, depth + 1);
        if (r.k === "skip") throw unsupported("a slice of struct{}");
        return { k: "slice", e: r };
      }
      case "array": {
        if (!(t.e.k === "name" && t.e.n === "byte")) throw unsupported("an array of anything but byte ([N]byte)");
        const n = this.eval(t.len, 0n, 0);
        if (n === null) throw new Error(`${at}: cannot evaluate the array length`);
        if (n < 0n || n > BigInt(Number.MAX_SAFE_INTEGER)) throw new Error(`${at}: bad array length ${n}`);
        return { k: "bytes", n: Number(n) };
      }
      case "struct":
        if (t.fields.length === 0) return { k: "skip" };
        throw unsupported("an anonymous struct");
      case "ptr":
        throw unsupported("a pointer");
      case "map":
        throw unsupported("a map");
      case "other":
        throw unsupported(t.what);
    }
    throw new Error(`${at}: unknown type expression`);
  }

  evalConst(name, depth) {
    const c = this.consts.get(name);
    if (c === undefined || depth > 32) return null;
    return this.eval(c.expr, c.iota, depth + 1);
  }

  /** Evaluates a constant integer expression; null if it cannot. */
  eval(toks, iota, depth) {
    const e = new Eval(toks, iota, this, depth);
    const v = e.expr(0);
    return v !== null && e.i === toks.length ? v : null;
  }
}

/** i128 checked arithmetic: null on overflow. */
const fit = (v) => (v === null || v > I128_MAX || v < I128_MIN ? null : v);

class Eval {
  constructor(toks, iota, ctx, depth) {
    this.t = toks;
    this.i = 0;
    this.iota = iota;
    this.ctx = ctx;
    this.depth = depth;
  }

  op() {
    const t = this.t[this.i];
    if (t === undefined || t.k !== "punct") return null;
    if (["*", "/", "%", "<<", ">>", "&", "&^"].includes(t.v)) return [t.v, 5];
    if (["+", "-", "|", "^"].includes(t.v)) return [t.v, 4];
    return null;
  }

  expr(min) {
    let l = this.unary();
    if (l === null) return null;
    for (let o = this.op(); o !== null && o[1] > min; o = this.op()) {
      const [op, prec] = o;
      this.i++;
      const r = this.expr(prec);
      if (r === null) return null;
      switch (op) {
        case "*":
          l = fit(l * r);
          break;
        case "/":
          l = r === 0n ? null : fit(l / r);
          break;
        case "%":
          l = r === 0n ? null : l % r;
          break;
        case "<<":
          // Rust's checked_shl fails only for shifts of 128 or more (bits
          // shifted out are dropped, as i128 wrapping).
          l = r < 0n || r >= 128n ? null : BigInt.asIntN(128, l << r);
          break;
        case ">>":
          l = r < 0n || r >= 128n ? null : l >> r;
          break;
        case "&":
          l = l & r;
          break;
        case "&^":
          l = l & ~r;
          break;
        case "+":
          l = fit(l + r);
          break;
        case "-":
          l = fit(l - r);
          break;
        case "|":
          l = l | r;
          break;
        case "^":
          l = l ^ r;
          break;
      }
      if (l === null) return null;
    }
    return l;
  }

  unary() {
    const t = this.t[this.i];
    if (t === undefined) return null;
    if (t.k === "punct") {
      if (t.v === "-") {
        this.i++;
        const v = this.unary();
        return v === null ? null : fit(-v);
      }
      if (t.v === "+") {
        this.i++;
        return this.unary();
      }
      if (t.v === "^") {
        this.i++;
        const v = this.unary();
        return v === null ? null : ~v;
      }
      if (t.v === "(") {
        this.i++;
        const v = this.expr(0);
        if (v === null) return null;
        const c = this.t[this.i];
        if (c === undefined || c.k !== "punct" || c.v !== ")") return null;
        this.i++;
        return v;
      }
      return null;
    }
    if (t.k === "int") {
      this.i++;
      return t.v;
    }
    if (t.k === "ident") {
      this.i++;
      const n = this.t[this.i];
      if (n !== undefined && n.k === "punct" && n.v === "(") return this.unary(); // a conversion, uint8(3)
      if (t.v === "iota") return this.iota;
      return this.ctx.evalConst(t.v, this.depth);
    }
    return null;
  }
}
