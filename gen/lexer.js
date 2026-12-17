// A lexer for the subset of Go that schema files use, with Go's automatic
// semicolon insertion. A port of greenpack-rs's greenpack-gen/src/lexer.rs.
//
// Tokens: {k: "ident", v: string} | {k: "int", v: bigint | null} (null: does
// not fit an i128) | {k: "float"} | {k: "str", v: string} | {k: "punct", v}
// | {k: "semi"} | {k: "eof"}, each with a line.

const PUNCTS = [
  "<<=", ">>=", "&^=", "...", "&&", "||", "<-", "++", "--", "==", "!=", "<=", ">=", ":=", "+=", "-=", "*=",
  "/=", "%=", "&=", "|=", "^=", "<<", ">>", "&^", "+", "-", "*", "/", "%", "&", "|", "^", "<", ">", "=",
  "!", "~", "(", ")", "[", "]", "{", "}", ",", ";", ".", ":",
];

export const I128_MAX = (1n << 127n) - 1n;
export const I128_MIN = -(1n << 127n);

const isDigit = (c) => c >= "0" && c <= "9";
const isAlpha = (c) => (c >= "a" && c <= "z") || (c >= "A" && c <= "Z");
const isAlnum = (c) => isDigit(c) || isAlpha(c);
const isIdentChar = (c) => c === "_" || isAlnum(c) || c.charCodeAt(0) >= 0x80;

/** Go inserts a semicolon at a newline after these tokens. */
function wantsSemi(t) {
  if (!t) return false;
  switch (t.k) {
    case "ident":
    case "int":
    case "float":
    case "str":
      return true;
    case "punct":
      return [")", "]", "}", "++", "--"].includes(t.v);
  }
  return false;
}

/** @param {string} src */
export function lex(src) {
  const out = [];
  let i = 0;
  let line = 1;
  const last = () => out[out.length - 1];
  while (i < src.length) {
    const c = src[i];
    if (c === "\n") {
      if (wantsSemi(last())) out.push({ k: "semi", line });
      line++;
      i++;
      continue;
    }
    if (c === " " || c === "\t" || c === "\r" || c === "\f" || c === "\v") {
      i++;
      continue;
    }
    if (src.startsWith("//", i)) {
      while (i < src.length && src[i] !== "\n") i++;
      continue;
    }
    if (src.startsWith("/*", i)) {
      const end = src.indexOf("*/", i + 2);
      if (end < 0) throw new Error(`line ${line}: unterminated comment`);
      const body = src.slice(i, end + 2);
      const nl = body.split("\n").length - 1;
      if (nl > 0 && wantsSemi(last())) out.push({ k: "semi", line });
      line += nl;
      i += body.length;
      continue;
    }
    const startLine = line;
    const push = (t) => out.push({ ...t, line: startLine });
    if (c === "_" || isAlpha(c) || c.charCodeAt(0) >= 0x80) {
      const s = i;
      while (i < src.length && isIdentChar(src[i])) i++;
      push({ k: "ident", v: src.slice(s, i) });
      continue;
    }
    if (isDigit(c) || (c === "." && i + 1 < src.length && isDigit(src[i + 1]))) {
      const s = i;
      const hex = src.startsWith("0x", i) || src.startsWith("0X", i);
      while (i < src.length) {
        const d = src[i];
        const prev = src[i - 1];
        const sign = (d === "+" || d === "-") && (hex ? prev === "p" || prev === "P" : prev === "e" || prev === "E");
        if (!(isAlnum(d) || d === "_" || d === "." || sign)) break;
        i++;
      }
      push(parseNumber(src.slice(s, i)));
      continue;
    }
    if (c === "`") {
      const end = src.indexOf("`", i + 1);
      if (end < 0) throw new Error(`line ${line}: unterminated raw string`);
      const body = src.slice(i + 1, end);
      line += body.split("\n").length - 1;
      push({ k: "str", v: body.replaceAll("\r", "") });
      i = end + 1;
      continue;
    }
    if (c === '"') {
      const r = unquote(src, i, '"');
      if (r === null) throw new Error(`line ${line}: bad string literal`);
      push({ k: "str", v: r[0] });
      i += r[1];
      continue;
    }
    if (c === "'") {
      const r = unquote(src, i, "'");
      const cps = r === null ? [] : [...r[0]];
      if (cps.length !== 1) throw new Error(`line ${line}: bad rune literal`);
      push({ k: "int", v: BigInt(cps[0].codePointAt(0)) });
      i += r[1];
      continue;
    }
    const p = PUNCTS.find((p) => src.startsWith(p, i));
    if (p === undefined) throw new Error(`line ${line}: unexpected character ${JSON.stringify(c)}`);
    push(p === ";" ? { k: "semi" } : { k: "punct", v: p });
    i += p.length;
  }
  if (wantsSemi(last())) out.push({ k: "semi", line });
  out.push({ k: "eof", line });
  return out;
}

const RADIX_DIGITS = { 16: /^[0-9a-f]+$/, 10: /^[0-9]+$/, 8: /^[0-7]+$/, 2: /^[01]+$/ };

function parseNumber(s) {
  const lower = s.replaceAll("_", "").toLowerCase();
  let digits;
  let radix;
  if (lower.startsWith("0x")) {
    const h = lower.slice(2);
    if (h.includes("p") || h.includes(".")) return { k: "float" };
    [digits, radix] = [h, 16];
  } else if (lower.startsWith("0o")) {
    [digits, radix] = [lower.slice(2), 8];
  } else if (lower.startsWith("0b")) {
    [digits, radix] = [lower.slice(2), 2];
  } else if (/[.ei]/.test(lower)) {
    return { k: "float" };
  } else if (lower.length > 1 && lower.startsWith("0")) {
    [digits, radix] = [lower.slice(1), 8];
  } else {
    [digits, radix] = [lower, 10];
  }
  if (!RADIX_DIGITS[radix].test(digits)) return { k: "int", v: null };
  let v = 0n;
  for (const d of digits) v = v * BigInt(radix) + BigInt(parseInt(d, 16));
  return { k: "int", v: v > I128_MAX ? null : v };
}

const utf8 = new TextEncoder();
const strictUtf8 = new TextDecoder("utf-8", { fatal: true, ignoreBOM: true });

/**
 * Decodes a Go interpreted string or rune literal at src[at]; returns
 * [value, length in chars] or null.
 */
function unquote(src, at, q) {
  const out = [];
  let i = at + 1;
  const hex = (n) => {
    const h = src.slice(i, i + n);
    return h.length === n && /^[0-9a-fA-F]+$/.test(h) ? parseInt(h, 16) : null;
  };
  while (i < src.length) {
    const c = src[i];
    if (c === q) {
      try {
        return [strictUtf8.decode(Uint8Array.from(out)), i + 1 - at];
      } catch {
        return null;
      }
    }
    if (c === "\n") return null;
    if (c !== "\\") {
      const cp = src.codePointAt(i);
      const ch = String.fromCodePoint(cp);
      out.push(...utf8.encode(ch));
      i += ch.length;
      continue;
    }
    const e = src[i + 1];
    if (e === undefined) return null;
    i += 2;
    const simple = { a: 7, b: 8, f: 12, n: 10, r: 13, t: 9, v: 11, "\\": 92, "'": 39, '"': 34 };
    if (e in simple) {
      out.push(simple[e]);
    } else if (e === "x") {
      const v = hex(2);
      if (v === null) return null;
      out.push(v);
      i += 2;
    } else if (e >= "0" && e <= "7") {
      const o = src.slice(i - 1, i + 2);
      if (!/^[0-7]{3}$/.test(o) || parseInt(o, 8) > 255) return null;
      out.push(parseInt(o, 8));
      i += 2;
    } else if (e === "u" || e === "U") {
      const n = e === "u" ? 4 : 8;
      const v = hex(n);
      if (v === null || v > 0x10ffff || (v >= 0xd800 && v <= 0xdfff)) return null;
      out.push(...utf8.encode(String.fromCodePoint(v)));
      i += n;
    } else {
      return null;
    }
  }
  return null;
}
