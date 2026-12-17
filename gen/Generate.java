import java.math.BigInteger;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.regex.Pattern;
import javax.lang.model.SourceVersion;

/** Standalone Go schema compiler. Run with java gen/Generate.java Wire wire.go. */
public final class Generate {
    private static final Pattern TOKEN =
        Pattern.compile("//[^\\n]*|/\\*(?s:.*?)\\*/|[ \\t\\r\\n]+|[A-Za-z0-9_]+|<<|>>|&\\^|"
            + "`[^`]*`|\"(?:[^\"\\\\\\n]|\\\\.)*+\"|'(?:[^'\\\\\\n]|\\\\.)*+'|.");
    private static final Pattern TAG = Pattern.compile("(?:^|\\s)([\\w.-]+):\"([^\"]*)\"");
    private static final Map<String, String> TYPES = Map.ofEntries(Map.entry("uint8", "u8:u08"),
        Map.entry("uint16", "u16:u16"), Map.entry("uint32", "u32:u32"), Map.entry("uint64", "u64:u64"),
        Map.entry("byte", "u8:byt"), Map.entry("bool", "bool:boo"), Map.entry("string", "str:str"),
        Map.entry("[]byte", "bin:bin"), Map.entry("struct{}", "skip:rct"));

    private static IllegalArgumentException error(String text) {
        return new IllegalArgumentException(text);
    }

    // Split only at the current declaration depth. Keep inner separators for
    // the subsequent passes over grouped declarations and struct fields.
    private static List<List<String>> statements(List<String> tokens) {
        var result = new ArrayList<List<String>>();
        var stack = new ArrayDeque<String>();
        int start = 0;
        for (int i = 0; i < tokens.size(); i++) {
            String t = tokens.get(i);
            if (List.of("(", "{", "[").contains(t))
                stack.push(t);
            if (List.of(")", "}", "]").contains(t)
                && (stack.isEmpty() || !List.of("()", "{}", "[]").contains(stack.pop() + t)))
                throw error("unbalanced " + t);
            if (t.equals(";") && stack.isEmpty()) {
                if (i > start)
                    result.add(tokens.subList(start, i));
                start = i + 1;
            }
        }
        if (!stack.isEmpty())
            throw error("unclosed " + stack.peek());
        if (start < tokens.size())
            result.add(tokens.subList(start, tokens.size()));
        return result;
    }

    private static List<String> tokens(String src) {
        var list = new ArrayList<String>();
        var m = TOKEN.matcher(src);
        boolean end = false;
        while (m.find()) {
            String t = m.group();
            if (t.isBlank() || t.startsWith("//") || t.startsWith("/*")) {
                if (end && t.contains("\n")) {
                    list.add(";");
                    end = false;
                }
                continue;
            }
            if (t.equals("/") && m.end() < src.length() && src.charAt(m.end()) == '*')
                throw error("unterminated comment");
            if (t.equals("\"") || t.equals("`"))
                throw error("unterminated string");
            list.add(t);
            end = Character.isLetterOrDigit(t.charAt(0)) || "_)]}`\":'".indexOf(t.charAt(0)) >= 0;
        }
        return list;
    }

    private record Constant(String type, List<String> expression, int iota) {}
    private record Field(String name, String key, String type, int zid) {}
    private final Map<String, List<String>> types = new LinkedHashMap<>();
    private final Map<String, Constant> constants = new LinkedHashMap<>();
    private final Set<String> time = new HashSet<>();
    private final Map<String, List<Field>> records = new LinkedHashMap<>();
    private String pkg;

    private static boolean exported(String s) {
        return s.matches("[A-Z][A-Za-z0-9_]*");
    }
    private static String unquote(String t) {
        if (t.length() < 2)
            throw error("expected quoted string");
        String body = t.substring(1, t.length() - 1);
        return t.startsWith("`") ? body : body.translateEscapes();
    }

    private void parse(String src) {
        var top = statements(tokens(src));
        if (top.isEmpty() || top.get(0).size() != 2 || !top.get(0).get(0).equals("package"))
            throw error("expected package declaration");
        String name = top.get(0).get(1);
        if (!name.matches("[A-Za-z_][A-Za-z_0-9]*"))
            throw error("invalid package");
        if (pkg != null && !pkg.equals(name))
            throw error("mixed Go packages");
        pkg = name;
        for (var d : top) {
            String kind = d.get(0);
            if (!List.of("const", "import", "type").contains(kind))
                continue;
            if (d.size() < 2)
                throw error("incomplete " + kind);
            var group = d.get(1).equals("(") ? statements(d.subList(2, d.size() - 1))
                                             : List.of(d.subList(1, d.size()));
            int iota = 0;
            Constant previous = null;
            for (var row : group) {
                String n = row.get(0);
                switch (kind) {
                    case "import" -> {
                        if (unquote(row.get(row.size() - 1)).equals("time"))
                            time.add(row.size() == 1 ? "time" : n);
                    }
                    case "type" -> {
                        if (row.size() < 2 || types.putIfAbsent(n, row.subList(1, row.size())) != null)
                            throw error("missing or duplicate type " + n);
                    }
                    case "const" -> {
                        int eq = row.indexOf("=");
                        if (eq > 0)
                            previous = new Constant(
                                eq == 2 ? row.get(1) : "", row.subList(eq + 1, row.size()), iota);
                        else if (previous != null && row.size() == 1)
                            previous = new Constant(previous.type, previous.expression, iota);
                        else
                            throw error("invalid const " + n);
                        if (!n.equals("_"))
                            constants.put(n, previous);
                        iota++;
                    }
                }
            }
        }
    }

    private final Map<String, BigInteger> values = new HashMap<>();
    private BigInteger constant(String name, int depth) {
        if (values.containsKey(name))
            return values.get(name);
        Constant c = constants.get(name);
        if (depth > 64 || c == null)
            throw error("unresolved constant " + name);
        BigInteger n = new Expression(c.expression, c.iota, depth + 1).evaluate();
        values.put(name, n);
        return n;
    }

    private final class Expression {
        final List<String> ts;
        final int iota, depth;
        int pos;
        Expression(List<String> ts, int iota, int depth) {
            this.ts = ts;
            this.iota = iota;
            this.depth = depth;
        }
        BigInteger evaluate() {
            BigInteger v = expr(0);
            if (pos != ts.size())
                throw error("invalid constant expression");
            return v;
        }
        boolean eat(String s) {
            if (pos >= ts.size() || !ts.get(pos).equals(s))
                return false;
            pos++;
            return true;
        }
        BigInteger atom() {
            if (eat("-"))
                return atom().negate();
            if (eat("+"))
                return atom();
            if (eat("^"))
                return atom().not();
            if (pos >= ts.size())
                throw error("missing operand");
            String s = ts.get(pos++);
            if (s.equals("(") || eat("(")) {
                BigInteger v = expr(0);
                if (!eat(")"))
                    throw error("expected )");
                return v;
            }
            if (s.equals("iota"))
                return BigInteger.valueOf(iota);
            if (!Character.isDigit(s.charAt(0)))
                return constant(s, depth);
            s = s.replace("_", "").toLowerCase(Locale.ROOT);
            int radix = s.startsWith("0x") ? 16 : s.startsWith("0b") ? 2 : s.startsWith("0") ? 8 : 10;
            return new BigInteger(s.matches("0[xbo].*") ? s.substring(2) : s, radix);
        }
        BigInteger expr(int min) {
            BigInteger a = atom();
            while (pos < ts.size()) {
                String op = ts.get(pos);
                int prec = switch (op) {
                    case "+", "-", "|", "^" -> 1;
                    case "*", "/", "%", "<<", ">>", "&", "&^" -> 2;
                    default -> 0;
                };
                if (prec <= min)
                    break;
                pos++;
                BigInteger b = expr(prec);
                if ((op.equals("<<") || op.equals(">>")) && (b.signum() < 0 || b.bitLength() > 7))
                    throw error("invalid shift");
                a = switch (op) {
                    case "+" -> a.add(b);
                    case "-" -> a.subtract(b);
                    case "*" -> a.multiply(b);
                    case "/" -> a.divide(b);
                    case "%" -> a.remainder(b);
                    case "<<" -> a.shiftLeft(b.intValue());
                    case ">>" -> a.shiftRight(b.intValue());
                    case "&" -> a.and(b);
                    case "&^" -> a.andNot(b);
                    case "|" -> a.or(b);
                    default -> a.xor(b);
                };
                if (a.bitLength() > 127)
                    throw error("constant overflow");
            }
            return a;
        }
    }

    private record Wire(String type, String clue) {}
    private Wire resolve(List<String> t, int depth) {
        if (depth > 32 || t.isEmpty())
            throw error("invalid or recursive type");
        String text = String.join("", t);
        if (t.size() >= 5 && t.get(0).equals("map") && t.get(1).equals("[") && t.get(3).equals("]")) {
            String key = t.get(2);
            if (!key.matches("string|byte|u?int(8|16|32|64)?"))
                throw error("unsupported map key " + key);
            Wire value = resolve(t.subList(4, t.size()), depth + 1);
            if (value.type.equals("skip"))
                throw error("unsupported map value");
            return new Wire("m" + key + ";" + value.type, "map");
        }
        String simple = TYPES.get(text);
        if (simple != null) {
            String[] parts = simple.split(":");
            return new Wire(parts[0], parts[1]);
        }
        if (t.size() == 3 && time.contains(t.get(0)) && t.get(1).equals(".")) {
            if (t.get(2).equals("Time"))
                return new Wire("time", "tim");
            if (t.get(2).equals("Duration"))
                return new Wire("dur", "dur");
        }
        if (t.get(0).equals("[") && t.size() >= 3) {
            if (t.get(1).equals("]")) {
                Wire elem = resolve(t.subList(2, t.size()), depth + 1);
                if (text.equals("[]uint8") || elem.type.equals("skip"))
                    throw error("unsupported " + text);
                return new Wire("[]" + elem.type, "slc");
            }
            if (text.endsWith("]byte")) {
                int n = new Expression(t.subList(1, t.size() - 2), 0, 0).evaluate().intValueExact();
                if (n < 0)
                    throw error("negative array length");
                return new Wire("#" + n, "ary");
            }
        }
        var decl = types.get(text);
        if (decl == null || decl.get(0).equals("="))
            throw error("unsupported type " + text);
        if (decl.get(0).equals("struct")) {
            if (!exported(text))
                throw error("private struct " + text);
            return new Wire(decl.size() == 3 ? "skip" : "@" + text, "rct");
        }
        return new Wire(resolve(decl, depth + 1).type, "rct");
    }

    private List<Field> fields(String name, List<String> body) {
        var fields = new ArrayList<Field>();
        var seen = new HashSet<String>();
        for (var row : statements(body)) {
            int end = row.size();
            var tags = new HashMap<String, String>();
            String last = row.get(end - 1);
            if (last.startsWith("`") || last.startsWith("\"")) {
                var m = TAG.matcher(unquote(last));
                while (m.find()) tags.putIfAbsent(m.group(1), m.group(2).trim());
                end--;
            }
            String[] msg = tags.getOrDefault("msg", "").split(",", -1);
            String rename = msg[0].trim();
            String z = tags.get("zid");
            boolean excluded = rename.equals("-") || (z != null && z.startsWith("-"));
            int zid = excluded ? -2 : z == null ? -1 : Integer.parseInt(z);
            if (!excluded) {
                for (int i = 1; i < msg.length; i++)
                    if (!List.of("", "omitempty", "deprecated").contains(msg[i].trim()))
                        throw error("unsupported msg option " + msg[i]);
            }
            int start = 1;
            while (start < end && row.get(start).equals(",")) start += 2;
            if (start >= end || (start > 1 && zid >= 0))
                throw error(name + ": invalid field " + row);
            for (int i = 0; i < start; i += 2) {
                String field = row.get(i);
                if (!exported(field))
                    continue;
                if (!seen.add(field))
                    throw error(name + ": duplicate " + field);
                try {
                    Wire w = excluded ? new Wire("skip", "") : resolve(row.subList(start, end), 0);
                    String key = rename.isEmpty() ? field : rename;
                    if (!key.matches("[A-Za-z0-9_]+") && !w.type.equals("skip"))
                        throw error("invalid wire key");
                    String id = zid < 0 ? "" : "zid" + (zid < 10 ? "0" : "") + zid;
                    key = w.type.equals("skip") ? "" : key + "_" + id + "_" + w.clue;
                    fields.add(new Field(field, key, w.type, zid));
                } catch (RuntimeException e) {
                    throw error(name + "." + field + ": " + e.getMessage());
                }
            }
        }
        if (fields.size() > 256)
            throw error(name + ": more than 256 fields");
        if (fields.stream().anyMatch(f -> f.zid >= 0)) {
            fields.sort(Comparator.comparingLong(f -> f.zid == -2 ? Long.MAX_VALUE : f.zid));
            for (int i = 0; i < fields.size(); i++) {
                Field f = fields.get(i);
                if (f.zid == -1)
                    throw error(name + "." + f.name + " has no zid");
                if (f.zid != -2 && f.zid != i)
                    throw error(
                        name + (i == 0 ? ": zids must start at 0" : ": gap or duplicate in zids"));
            }
        }
        return fields;
    }

    private final Set<String> active = new HashSet<>(), done = new HashSet<>();
    private void visit(String name) {
        if (done.contains(name))
            return;
        if (!active.add(name))
            throw error("recursive value type " + name);
        for (Field f : records.get(name))
            if (f.type.startsWith("@"))
                visit(f.type.substring(1));
        active.remove(name);
        done.add(name);
    }

    private String generate(String target) {
        int dot = target.lastIndexOf('.');
        String name = target.substring(dot + 1);
        if (!SourceVersion.isName(target) || !exported(name) || name.equals("Greenpack"))
            throw error("invalid target " + target);
        types.forEach((n, t) -> {
            if (exported(n) && t.get(0).equals("struct")) {
                if (t.size() < 3 || !t.get(1).equals("{") || !t.get(t.size() - 1).equals("}"))
                    throw error("invalid struct " + n);
                records.put(n, fields(n, t.subList(2, t.size() - 1)));
            }
        });
        var out = new StringBuilder("// Generated by greenpack from Go package " + pkg + "\n");
        if (dot >= 0)
            out.append("package " + target.substring(0, dot) + ";\n");
        out.append("import greenpack.Greenpack;\npublic final class " + name + " {\n");
        constants.forEach((n, c) -> {
            if (!exported(n) || c.type.isEmpty())
                return;
            Wire w;
            try {
                w = resolve(List.of(c.type), 0);
            } catch (IllegalArgumentException e) {
                return;
            }
            if (!w.type.startsWith("u"))
                return;
            BigInteger v = constant(n, 0);
            if (v.signum() < 0 || v.bitLength() > Integer.parseInt(w.type.substring(1)))
                throw error("out of range: " + n);
            out.append("    public static final long " + n + " = 0x" + v.toString(16) + "L;\n");
        });
        var lines = new StringJoiner(",\n        ");
        records.forEach((n, fs) -> {
            visit(n);
            long count = fs.stream().filter(f -> f.zid >= 0).count();
            var row = new StringBuilder(n + " " + (count == 0 ? -1 : count));
            for (Field f : fs) row.append(" " + f.name + ":" + f.key + ":" + f.type);
            lines.add("\"" + row + "\"");
        });
        return out + "    public static final Greenpack codec = new Greenpack(\n        " + lines
            + ");\n}\n";
    }

    public static void main(String[] args) {
        try {
            if (args.length < 2)
                throw error("usage: java gen/Generate.java Wire schema.go ...");
            var gen = new Generate();
            for (int i = 1; i < args.length; i++) gen.parse(Files.readString(Path.of(args[i])));
            System.out.print(gen.generate(args[0]));
        } catch (Exception e) {
            System.err.println("greenpack: " + e.getMessage());
            System.exit(1);
        }
    }
}
