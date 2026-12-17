// A parser for Go schema files: package, imports, type and const
// declarations; var and func declarations are skipped. A port of
// greenpack-rs's greenpack-gen/src/parser.rs.
//
// TypeExpr: {k: "name", n} | {k: "qual", p, n} | {k: "ptr", e} | {k: "slice", e}
// | {k: "array", len: Token[], e} | {k: "map", key, val} | {k: "struct", fields}
// | {k: "other", what}.

import { lex } from "./lexer.js";

const isP = (t, p) => t.k === "punct" && t.v === p;
const isIdent = (t, s) => t.k === "ident" && (s === undefined || t.v === s);

function show(t) {
  switch (t.k) {
    case "ident":
    case "str":
    case "punct":
      return `${t.k} ${JSON.stringify(t.v)}`;
    case "int":
      return `int ${t.v}`;
    default:
      return t.k;
  }
}

class P {
  constructor(toks) {
    this.t = toks;
    this.i = 0;
  }
  peek() {
    return this.t[this.i];
  }
  peekAt(k) {
    return this.t[Math.min(this.i + k, this.t.length - 1)];
  }
  line() {
    return this.t[this.i].line;
  }
  next() {
    const t = this.t[this.i];
    if (this.i < this.t.length - 1) this.i++;
    return t;
  }
  err(msg) {
    return new Error(`line ${this.line()}: ${msg} (at ${show(this.peek())})`);
  }
  isP(p) {
    return isP(this.peek(), p);
  }
  isKw(k) {
    return isIdent(this.peek(), k);
  }
  expectP(p) {
    if (!this.isP(p)) throw this.err(`expected ${JSON.stringify(p)}`);
    this.next();
  }
  ident() {
    const t = this.peek();
    if (t.k !== "ident") throw this.err("expected identifier");
    this.next();
    return t.v;
  }
  skipSemis() {
    while (this.peek().k === "semi") this.next();
  }
  endSpec() {
    const t = this.peek();
    if (t.k === "semi") {
      this.next();
      return;
    }
    if (isP(t, ")") || isP(t, "}") || t.k === "eof") return;
    throw this.err("expected end of declaration");
  }

  /** Skips a balanced group starting at the current opening bracket. */
  skipGroup() {
    let depth = 0;
    for (;;) {
      const t = this.next();
      if (isP(t, "(") || isP(t, "[") || isP(t, "{")) depth++;
      else if (isP(t, ")") || isP(t, "]") || isP(t, "}")) {
        depth--;
        if (depth === 0) return;
      } else if (t.k === "eof") throw this.err("unbalanced brackets");
    }
  }

  /** Skips to the next semicolon outside brackets. */
  skipDecl() {
    for (;;) {
      const t = this.peek();
      if (t.k === "semi") {
        this.next();
        return;
      }
      if (t.k === "eof") return;
      if (isP(t, "(") || isP(t, "[") || isP(t, "{")) this.skipGroup();
      else this.next();
    }
  }

  file() {
    const f = { package: "", imports: [], types: [], consts: [] };
    this.skipSemis();
    if (!this.isKw("package")) throw this.err("expected package clause");
    this.next();
    f.package = this.ident();
    for (;;) {
      this.skipSemis();
      const t = this.peek();
      if (t.k === "eof") return f;
      if (isIdent(t, "import")) {
        this.next();
        this.group(() => {
          let name = null;
          if (this.peek().k === "ident") name = this.next().v;
          else if (this.isP(".")) {
            this.next();
            name = ".";
          }
          const pt = this.next();
          if (pt.k !== "str") {
            this.i--;
            throw this.err("expected import path");
          }
          const local = name ?? pt.v.split("/").pop();
          f.imports.push([local, pt.v]);
          this.endSpec();
        });
      } else if (isIdent(t, "type")) {
        this.next();
        this.group(() => {
          f.types.push(this.typeSpec());
          this.endSpec();
        });
      } else if (isIdent(t, "const")) {
        this.next();
        let iota = 0n;
        const prev = { ty: null, exprs: [] };
        this.group(() => {
          this.constSpec(f.consts, iota, prev);
          iota++;
          this.endSpec();
        });
      } else if (isIdent(t, "var")) {
        this.next();
        this.skipDecl();
      } else if (isIdent(t, "func")) {
        this.next();
        this.skipFunc();
      } else {
        throw this.err("expected declaration");
      }
    }
  }

  /** One spec or a parenthesized group of them. */
  group(spec) {
    if (this.isP("(")) {
      this.next();
      for (;;) {
        this.skipSemis();
        if (this.isP(")")) {
          this.next();
          return;
        }
        spec();
      }
    }
    spec();
  }

  skipFunc() {
    for (;;) {
      const t = this.peek();
      if (t.k === "semi" || t.k === "eof") return this.skipDecl();
      if (isIdent(t, "struct") || isIdent(t, "interface")) {
        this.next();
        if (this.isP("{")) this.skipGroup();
      } else if (isP(t, "(") || isP(t, "[")) {
        this.skipGroup();
      } else if (isP(t, "{")) {
        this.skipGroup();
        return this.endSpec();
      } else {
        this.next();
      }
    }
  }

  typeSpec() {
    const line = this.line();
    const name = this.ident();
    let generic = false;
    // `type X[T any] ...` versus `type X [N]T`: type parameters start with
    // an identifier that is not followed by `]`.
    if (this.isP("[") && this.peekAt(1).k === "ident" && !isP(this.peekAt(2), "]")) {
      this.skipGroup();
      generic = true;
    }
    const alias = this.isP("=");
    if (alias) this.next();
    const ty = this.ty();
    return { name, ty, generic, alias, line };
  }

  startsType() {
    const t = this.peek();
    return t.k === "ident" || (t.k === "punct" && ["*", "[", "(", "<-"].includes(t.v));
  }

  ty() {
    const t = this.peek();
    if (isIdent(t, "struct")) {
      this.next();
      this.expectP("{");
      const fields = [];
      for (;;) {
        this.skipSemis();
        if (this.isP("}")) {
          this.next();
          return { k: "struct", fields };
        }
        fields.push(this.field());
      }
    }
    if (isIdent(t, "map")) {
      this.next();
      this.expectP("[");
      const key = this.ty();
      this.expectP("]");
      return { k: "map", key, val: this.ty() };
    }
    if (isIdent(t, "interface")) {
      this.next();
      this.skipGroup();
      return { k: "other", what: "interface" };
    }
    if (isIdent(t, "func")) {
      this.next();
      this.skipGroup();
      if (this.isP("(")) this.skipGroup();
      else if (this.startsType()) this.ty();
      return { k: "other", what: "func" };
    }
    if (isIdent(t, "chan")) {
      this.next();
      if (this.isP("<-")) this.next();
      this.ty();
      return { k: "other", what: "chan" };
    }
    if (isP(t, "<-")) {
      this.next();
      this.ty();
      return { k: "other", what: "chan" };
    }
    if (t.k === "ident") {
      this.next();
      let r;
      if (this.isP(".")) {
        this.next();
        r = { k: "qual", p: t.v, n: this.ident() };
      } else {
        r = { k: "name", n: t.v };
      }
      if (this.isP("[")) {
        this.skipGroup();
        return { k: "other", what: "generic instantiation" };
      }
      return r;
    }
    if (isP(t, "*")) {
      this.next();
      return { k: "ptr", e: this.ty() };
    }
    if (isP(t, "(")) {
      this.next();
      const r = this.ty();
      this.expectP(")");
      return r;
    }
    if (isP(t, "[")) {
      this.next();
      if (this.isP("]")) {
        this.next();
        return { k: "slice", e: this.ty() };
      }
      const len = [];
      let depth = 0;
      for (;;) {
        const u = this.next();
        if (isP(u, "]") && depth === 0) break;
        if (u.k === "eof") throw this.err("unterminated array length");
        if (isP(u, "(") || isP(u, "[")) depth++;
        if (isP(u, ")") || isP(u, "]")) depth--;
        len.push(u);
      }
      return { k: "array", len, e: this.ty() };
    }
    throw this.err("expected type");
  }

  field() {
    const line = this.line();
    const a = this.peek();
    const b = this.peekAt(1);
    const embedded =
      isP(a, "*") || (a.k === "ident" && (isP(b, ".") || b.k === "semi" || b.k === "str" || isP(b, "}")));
    const names = [];
    if (!embedded) {
      names.push(this.ident());
      while (this.isP(",")) {
        this.next();
        names.push(this.ident());
      }
    }
    const ty = this.ty();
    let tag = null;
    if (this.peek().k === "str") tag = this.next().v;
    if (!this.isP("}")) {
      if (this.peek().k !== "semi") throw this.err("expected end of field");
      this.next();
    }
    return { names, ty, tag, line };
  }

  constSpec(out, iota, prev) {
    const names = [this.ident()];
    while (this.isP(",")) {
      this.next();
      names.push(this.ident());
    }
    let ty = null;
    if (!this.isP("=") && this.peek().k !== "semi" && !this.isP(")")) ty = this.ty();
    if (this.isP("=")) {
      this.next();
      const exprs = [[]];
      let depth = 0;
      for (;;) {
        const t = this.peek();
        if (t.k === "semi" || t.k === "eof") break;
        if (isP(t, ")") && depth === 0) break;
        if (isP(t, ",") && depth === 0) {
          this.next();
          exprs.push([]);
          continue;
        }
        if (isP(t, "(") || isP(t, "[") || isP(t, "{")) depth++;
        else if (isP(t, ")") || isP(t, "]") || isP(t, "}")) depth--;
        exprs[exprs.length - 1].push(this.next());
      }
      prev.ty = ty;
      prev.exprs = exprs;
    } else {
      ty = prev.ty;
    }
    names.forEach((name, k) => out.push({ name, ty, expr: prev.exprs[k] ?? [], iota }));
  }
}

/** @param {string} src */
export function parse(src) {
  return new P(lex(src)).file();
}
