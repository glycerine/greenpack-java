package greenpack;

import static java.nio.charset.StandardCharsets.*;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.util.*;
import java.util.regex.Pattern;

/** A reusable codec for one Go package. Struct values use exported Go field names. */
public final class Greenpack {
    public record Time(long seconds, int nanos) {
        public Time {
            if (nanos < 0 || nanos >= 1_000_000_000)
                throw new IllegalArgumentException("nanos");
        }
        public static final Time ZERO = new Time(-62135596800L, 0);
    }
    public record Decoded(Map<String, Object> value, int consumed) {}
    public static final class Failure extends IllegalArgumentException {
        private static final long serialVersionUID = 1;
        public final String kind;
        public final int offset;
        Failure(String kind, int offset) {
            super(kind + " at " + offset);
            this.kind = kind;
            this.offset = offset;
        }
    }

    private record Field(String name, String key, String type, byte[] encoded) {}
    private static final class Schema {
        final int count;
        final List<Field> fields = new ArrayList<>();
        final Map<String, Integer> index = new HashMap<>();
        final boolean critical;
        Schema(String[] parts) {
            count = Integer.parseInt(parts[1]);
            for (int i = 2; i < parts.length; i++) {
                String[] f = parts[i].split(":");
                Writer w = new Writer();
                w.string(f[1]);
                index.putIfAbsent(f[1], fields.size());
                fields.add(new Field(f[0], f[1], f[2], w.toByteArray()));
            }
            critical =
                count > 0 && fields.get(0).name.equals("Critical") && fields.get(0).type.equals("[]u16");
        }
    }
    private final Map<String, Schema> schemas = new HashMap<>();

    /** Called by generated schema classes. */
    public Greenpack(String... rows) {
        for (String row : rows) {
            String[] parts = row.split(" ");
            schemas.put("@" + parts[0], new Schema(parts));
        }
    }

    private Schema schema(String type) {
        Schema s = schemas.get(type);
        if (s == null)
            throw new IllegalArgumentException("Unknown type " + type);
        return s;
    }

    public Map<String, Object> zero(String name) {
        var value = new HashMap<String, Object>();
        for (Field f : schema("@" + name).fields)
            if (!f.type.equals("skip"))
                value.put(f.name, initial(f.type));
        return value;
    }

    private Object initial(String t) {
        return switch (t.charAt(0)) {
            case 'm' -> new LinkedHashMap<>();
            case '@' -> zero(t.substring(1));
            case '[' -> new ArrayList<>();
            case '#' -> new byte[Integer.parseInt(t.substring(1))];
            default ->
                switch (t) {
                    case "time" -> Time.ZERO;
                    case "bin" -> new byte[0];
                    case "bool" -> false;
                    case "str" -> "";
                    default -> 0L;
                };
        };
    }

    private long cost(String t) {
        return switch (t.charAt(0)) {
            case '@' -> {
                long n = 0;
                for (Field f : schema(t).fields) n += cost(f.type);
                yield Math.max(8, (n + 7) & ~7L);
            }
            case 'm' -> 8;
            case '#' -> Integer.parseInt(t.substring(1));
            case 'u' -> Integer.parseInt(t.substring(1)) / 8;
            default ->
                switch (t) {
                    case "time" -> 16;
                    case "dur" -> 8;
                    case "bool" -> 1;
                    case "skip" -> 0;
                    default -> 24;
                };
        };
    }

    private static boolean empty(String t, Object v) {
        if (t.startsWith("m")) return ((Map<?,?>)v).isEmpty();
        if (t.startsWith("u"))
            return Long.valueOf(0).equals(v);
        if (t.startsWith("["))
            return ((List<?>) v).isEmpty();
        if (t.startsWith("#"))
            return t.equals("#0") && ((byte[]) v).length == 0;
        return switch (t) {
            case "str" -> "".equals(v);
            case "bin" -> ((byte[]) v).length == 0;
            case "bool" -> Boolean.FALSE.equals(v);
            case "time" -> Time.ZERO.equals(v);
            default -> false;
        };
    }

    // Headers share the fixed, 8-, 16- and 32-bit length choices.
    private enum Header {
        MAP(128, 15, -1, 222),
        ARRAY(144, 15, -1, 220),
        STR(160, 31, 217, 218),
        BIN(0, -1, 196, 197);
        final int base, max, b8, b16;
        Header(int base, int max, int b8, int b16) {
            this.base = base;
            this.max = max;
            this.b8 = b8;
            this.b16 = b16;
        }
        boolean fixed(int b) {
            return b >= base && b <= base + max;
        }
        boolean matches(int b) {
            return fixed(b) || b == b8 || b == b16 || b == b16 + 1;
        }
        int width(long n) {
            return n <= max ? 0 : b8 >= 0 && n <= 255 ? 1 : n <= 65535 ? 2 : 4;
        }
    }
    private static int uintWidth(long v) {
        return v < 0 || v > 0xffffffffL ? 8 : v > 65535 ? 4 : v > 255 ? 2 : v > 127 ? 1 : 0;
    }
    private static int keyBits(String key) {
        if (key.equals("byte"))
            return 8;
        String width = key.substring(key.indexOf("int") + 3);
        return width.isEmpty() ? 64 : Integer.parseInt(width);
    }
    private static int signedWidth(long n) {
        return n >= -32 && n <= 127 ? 0
            : n >= -128 && n < 0    ? 1
            : n == (short) n        ? 2
            : n == (int) n          ? 4
                                    : 8;
    }

    private void writeMap(Writer w, String t, Map<?, ?> m) {
        int split = t.indexOf(';');
        String key = t.substring(1, split), elem = t.substring(split + 1);
        w.header(Header.MAP, m.size());
        if (key.equals("string") && !w.strict) {
            for (var item : m.entrySet()) {
                w.string((String) item.getKey());
                write(w, elem, item.getValue());
            }
        } else if (key.equals("string")) {
            // Java String order uses UTF-16. Sort the actual UTF-8 payloads.
            record Item(byte[] bytes, Object value) {}
            var entries = new ArrayList<Item>(m.size());
            m.forEach((k, v) -> entries.add(new Item(utf8((String) k), v)));
            entries.sort((a, b) -> Arrays.compareUnsigned(a.bytes(), b.bytes()));
            for (var item : entries) {
                w.header(Header.STR, item.bytes().length);
                w.writeBytes(item.bytes());
                write(w, elem, item.value());
            }
        } else {
            boolean signed = key.startsWith("int");
            int bits = keyBits(key);
            var entries = m.entrySet();
            Iterable<? extends Map.Entry<?, ?>> ordered = entries;
            if (w.strict) {
                var sorted = new ArrayList<>(entries);
                sorted.sort((a, b)
                                -> signed ? Long.compare((Long) a.getKey(), (Long) b.getKey())
                                          : Long.compareUnsigned((Long) a.getKey(), (Long) b.getKey()));
                ordered = sorted;
            }
            for (var item : ordered) {
                long n = (Long) item.getKey();
                if (signed) {
                    int shift = 64 - bits;
                    if (n << shift >> shift != n)
                        throw new IllegalArgumentException(key);
                    int width = signedWidth(n);
                    w.write(width == 0 ? (int) n : 208 + Integer.numberOfTrailingZeros(width));
                    w.be(n, width);
                } else
                    write(w, "u" + bits, n);
                write(w, elem, item.getValue());
            }
        }
    }

    private static byte[] utf8(String v) {
        if (!UTF_8.newEncoder().canEncode(v))
            throw new IllegalArgumentException("invalid UTF-16");
        return v.getBytes(UTF_8);
    }

    private static final class Writer extends ByteArrayOutputStream {
        boolean strict;
        void be(long n, int width) {
            for (int i = width - 1; i >= 0; i--) write((int) (n >>> (8 * i)));
        }
        void header(Header h, int n) {
            int width = h.width(n);
            write(switch (width) {
                case 0 -> h.base + n;
                case 1 -> h.b8;
                case 2 -> h.b16;
                default -> h.b16 + 1;
            });
            be(n, width);
        }
        void string(String v) {
            byte[] bytes = utf8(v);
            header(Header.STR, bytes.length);
            writeBytes(bytes);
        }
    }

    public byte[] encode(String name, Map<String, Object> value) {
        Writer w = new Writer();
        write(w, "@" + name, value);
        return w.toByteArray();
    }

    public byte[] encodeStrict(String name, Map<String, Object> value) {
        Writer w = new Writer();
        w.strict = true;
        write(w, "@" + name, value);
        return w.toByteArray();
    }

    private void write(Writer w, String t, Object value) {
        Objects.requireNonNull(value, t);
        switch (t.charAt(0)) {
            case 'm' -> writeMap(w,t,(Map<?,?>)value);
            case '@' -> {
                Schema s = schema(t);
                Map<?,?> m = (Map<?,?>)value;
                int n = 0;
                for (Field f : s.fields)
                    if (!f.type.equals("skip") && !empty(f.type, m.get(f.name)))
                        n++;
                w.header(Header.MAP, n);
                for (Field f : s.fields) {
                    if (f.type.equals("skip"))
                        continue;
                    Object v = m.get(f.name);
                    if (empty(f.type, v))
                        continue;
                    w.writeBytes(f.encoded);
                    write(w, f.type, v);
                }
            }
            case '[' -> {
                List<?> l = (List<?>) value;
                w.header(Header.ARRAY, l.size());
                String elem = t.substring(2);
                for (Object e : l) write(w, elem, e);
            }
            case 'u' -> {
                long n = (Long) value;
                int bits = Integer.parseInt(t.substring(1));
                if (bits < 64 && (n >>> bits) != 0)
                    throw new IllegalArgumentException(t);
                int width = uintWidth(n);
                w.write(width == 0 ? (int) n : 204 + Integer.numberOfTrailingZeros(width));
                w.be(n, width);
            }
            default -> {
                switch (t) {
                    case "time" -> {
                        Time v = (Time) value;
                        w.write(199);
                        w.write(12);
                        w.write(5);
                        w.be(v.seconds, 8);
                        w.be(v.nanos, 4);
                    }
                    case "dur" -> {
                        w.write(199);
                        w.write(9);
                        w.write(7);
                        w.write(211);
                        w.be((Long) value, 8);
                    }
                    case "str" -> w.string((String) value);
                    case "bool" -> w.write((Boolean) value ? 195 : 194);
                    default -> {
                        byte[] b = (byte[]) value;
                        if (!t.equals("bin") && b.length != Integer.parseInt(t.substring(1)))
                            throw new IllegalArgumentException(t);
                        w.header(Header.BIN, b.length);
                        w.writeBytes(b);
                    }
                }
            }
        }
    }

    public Map<String, Object> decodeStrict(String name, byte[] bytes) {
        Reader r = new Reader(bytes, true);
        var value = new HashMap<String, Object>();
        r.record(schema("@" + name), value, 0);
        if (r.pos != bytes.length)
            throw new Failure("Trailing", r.pos);
        return value;
    }

    public Decoded decodeLenient(String name, byte[] bytes) {
        Reader r = new Reader(bytes, false);
        var value = new HashMap<String, Object>();
        r.record(schema("@" + name), value, 0);
        if (r.badString >= 0 && hasInvalidString(value))
            throw new Failure("Utf8", r.badString);
        return new Decoded(value, r.pos);
    }

    // Check after decoding because later fields can replace malformed text.
    private static final String INVALID = new String();

    private static boolean hasInvalidString(Object value) {
        if (value == INVALID)
            return true;
        if (value instanceof Map<?, ?> obj)
            value = obj.values();
        if (value instanceof Collection<?> items)
            for (Object item : items)
                if (hasInvalidString(item))
                    return true;
        return false;
    }

    private static final Pattern KEY =
        Pattern.compile("[a-zA-Z0-9_]+_(?:zid([0-9]{2}|[1-9][0-9]{2,19}))?_[a-z0-9]{3}");

    private final class Reader {
        final byte[] b;
        final boolean strict;
        int pos, badString = -1;
        long budget;
        Reader(byte[] b, boolean strict) {
            this.b = b;
            this.strict = strict;
            budget = b.length * 64L + (1 << 20);
        }
        void require(long n, int at) {
            if (n > b.length - pos)
                throw new Failure("Short", at);
        }
        int peek() {
            require(1, pos);
            return b[pos] & 255;
        }
        long be(int width, int at) {
            require(width, at);
            long v = 0;
            while (width-- > 0) v = (v << 8) | (b[pos++] & 255);
            return v;
        }
        void canonical(boolean ok, int at) {
            if (strict && !ok)
                throw new Failure("NonCanonical", at);
        }
        long length(Header h) {
            int at = pos, lead = peek();
            pos++;
            if (h.fixed(lead))
                return lead - h.base;
            if (!h.matches(lead))
                throw new Failure("Type", at);
            int width = lead == h.b8 ? 1 : lead == h.b16 ? 2 : 4;
            long n = be(width, at);
            canonical(h.width(n) == width, at);
            return n;
        }
        int count(Header h) {
            int at = pos;
            long n = length(h);
            require(h == Header.MAP ? 2 * n : n, at);
            return (int) n;
        }
        long uint(int bits) {
            int at = pos, lead = peek();
            pos++;
            if (lead < 128)
                return lead;
            if (lead < 204 || lead > 207)
                throw new Failure("Type", at);
            int width = 1 << (lead - 204);
            long n = be(width, at);
            canonical(uintWidth(n) == width, at);
            if (bits < 64 && (n >>> bits) != 0)
                throw new Failure("Overflow", at);
            return n;
        }
        String string(boolean key) {
            int at = pos, n = count(Header.STR);
            pos += n;
            if (key)
                return new String(b, pos - n, n, ISO_8859_1);
            try {
                return UTF_8.newDecoder().decode(ByteBuffer.wrap(b, pos - n, n)).toString();
            } catch (CharacterCodingException e) {
                if (strict)
                    throw new Failure("Utf8", at);
                if (badString < 0)
                    badString = at;
                return INVALID;
            }
        }
        Time time() {
            int at = pos;
            require(15, at);
            if (peek() != 199 || b[pos + 1] != 12)
                throw new Failure("Type", at);
            if (b[pos + 2] != 5)
                throw new Failure("Ext", at);
            pos += 3;
            long seconds = be(8, at);
            int ns = (int) be(4, at);
            canonical(ns >= 0 && ns < 1000000000, at);
            return new Time(seconds + Math.floorDiv(ns, 1000000000), Math.floorMod(ns, 1000000000));
        }
        long duration() {
            int at = pos;
            require(4, at);
            int n = b[pos + 1] & 255;
            if (peek() != 199 || n > 9)
                throw new Failure("Type", at);
            require(3 + n, at);
            if (b[pos + 2] != 7)
                throw new Failure("Ext", at);
            pos += 3;
            int lead = peek();
            canonical(n == 9 && lead == 211, at);
            if (n == 0)
                throw new Failure("Short", pos);
            long v;
            if (lead == 192)
                v = 0;
            else if (lead < 128 || lead >= 224)
                v = b[pos];
            else {
                if (lead < 208 || lead > 211)
                    throw new Failure("Type", pos);
                int width = 1 << (lead - 208), shift = 64 - 8 * width;
                if (width >= n)
                    throw new Failure("Short", pos);
                pos++;
                v = be(width, at) << shift >> shift;
            }
            pos = at + 3 + n;
            return v;
        }

        long signed(int bits) {
            int at = pos, lead = peek();
            pos++;
            if (lead < 128 || lead >= 224)
                return (byte) lead;
            if (lead < 208 || lead > 211)
                throw new Failure("Type", at);
            int width = 1 << (lead - 208), shift = 64 - 8 * width;
            long n = be(width, at) << shift >> shift;
            canonical(signedWidth(n) == width, at);
            shift = 64 - bits;
            if (n << shift >> shift != n)
                throw new Failure("Overflow", at);
            return n;
        }

        Map<Object, Object> map(String t, int depth) {
            int at = pos;
            if (depth >= (strict ? 64 : 512))
                throw new Failure("Depth", at);
            int split = t.indexOf(';'), n = count(Header.MAP);
            String key = t.substring(1, split), elem = t.substring(split + 1);
            boolean str = key.equals("string"), sign = key.startsWith("int");
            int bits = str ? 0 : keyBits(key);
            long charge = 16 + (str ? 16 : bits / 8) + cost(elem);
            if (n > budget / charge)
                throw new Failure("TooLarge", at);
            budget -= n * charge;
            var out = new LinkedHashMap<Object, Object>();
            long prev = 0;
            int start = 0, end = 0;
            for (int i = 0; i < n; i++) {
                int k = pos;
                Object id;
                if (peek() == 192) {
                    if (strict)
                        throw new Failure("Nil", k);
                    pos++;
                    id = str ? "" : 0L;
                } else if (str) {
                    String text = string(false);
                    if (text == INVALID)
                        throw new Failure("Utf8", k);
                    id = text;
                    if (strict) {
                        int payload = k + 1 + switch (b[k] & 255) {
                            case 217 -> 1;
                            case 218 -> 2;
                            case 219 -> 4;
                            default -> 0;
                        };
                        canonical(
                            i == 0 || Arrays.compareUnsigned(b, start, end, b, payload, pos) < 0, k);
                        start = payload;
                        end = pos;
                    }
                } else {
                    long v = sign ? signed(bits) : uint(bits);
                    canonical(i == 0 || (sign ? v > prev : Long.compareUnsigned(v, prev) > 0), k);
                    prev = v;
                    id = v;
                }
                out.put(id, read(elem, null, depth + 1));
            }
            return out;
        }

        @SuppressWarnings("unchecked")
        Object read(String t, Object old, int depth) {
            int at = pos;
            if (peek() == 192) {
                if (strict)
                    throw new Failure("Nil", at);
                pos++;
                return initial(t);
            }
            switch (t.charAt(0)) {
                case 'm':
                    return map(t, depth);
                case '@':
                    if (old == null)
                        old = new HashMap<String, Object>();
                    record
                    (schema(t), (Map<String, Object>) old, depth);
                    return old;
                case '[':
                    int n = count(Header.ARRAY);
                    String elem = t.substring(2);
                    List<Object> values = old == null ? new ArrayList<>() : (List<Object>) old;
                    if (n > values.size()) {
                        long size = n * Math.max(1, cost(elem));
                        if (size > budget)
                            throw new Failure("TooLarge", at);
                        budget -= size;
                        values = new ArrayList<>(n);
                        for (int i = 0; i < n; i++) values.add(read(elem, null, depth));
                    } else {
                        values.subList(n, values.size()).clear();
                        for (int i = 0; i < n; i++) values.set(i, read(elem, values.get(i), depth));
                    }
                    return values;
                case 'u':
                    return uint(Integer.parseInt(t.substring(1)));
                case 'b':
                    if (t.equals("bool")) {
                        int lead = peek();
                        if (lead != 194 && lead != 195)
                            throw new Failure("Type", at);
                        pos++;
                        return lead == 195;
                    }
                    break;
                case 's':
                    return string(false);
                case 'd':
                    return duration();
                case 't':
                    return time();
            }
            long size = length(Header.BIN);
            if (t.startsWith("#") && size != Integer.parseInt(t.substring(1)))
                throw new Failure("ArrayLength", at);
            require(size, at);
            int start = pos;
            pos += (int) size;
            return Arrays.copyOfRange(b, start, pos);
        }

        // A null schema means we are validating a future struct during strict skip.
        void record(Schema s, Map<String, Object> value, int depth) {
            if (depth >= (strict ? 64 : 512))
                throw new Failure("Depth", pos);
            int total;
            if (peek() == 192) {
                if (strict)
                    throw new Failure("Nil", pos);
                pos++;
                total = 0;
            } else
                total = count(Header.MAP);
            boolean fresh = s == null || value.isEmpty();
            int size = s == null ? 0 : s.fields.size();
            boolean[] seen = new boolean[size];
            long last = 0;
            for (int i = 0; i < total; i++) {
                int at = pos;
                String key;
                if (!strict && peek() == 192) {
                    pos++;
                    key = "";
                } else {
                    if (strict && !Header.STR.matches(peek()))
                        throw new Failure("BadKey", at);
                    key = string(true);
                }
                int idx = s == null ? -1 : s.index.getOrDefault(key, -1);
                if (strict) {
                    var match = KEY.matcher(key);
                    if (!match.matches())
                        throw new Failure("BadKey", at);
                    long zid;
                    if (s != null && s.count < 0) {
                        if (idx < 0)
                            throw new Failure("BadKey", at);
                        zid = idx;
                    } else {
                        if (match.group(1) == null)
                            throw new Failure("BadKey", at);
                        try {
                            zid = Long.parseUnsignedLong(match.group(1));
                        } catch (NumberFormatException e) {
                            throw new Failure("BadKey", at);
                        }
                        idx = s != null && Long.compareUnsigned(zid, s.count) < 0 ? (int) zid : -1;
                    }
                    canonical(i == 0 || Long.compareUnsigned(zid, last) > 0, at);
                    last = zid;
                }
                if (idx < 0 || s.fields.get(idx).type.equals("skip")) {
                    if (strict)
                        skipStrict(depth + 1, key.endsWith("_map"));
                    else
                        skipLenient();
                    continue;
                }
                Field f = s.fields.get(idx);
                if (strict && !f.key.equals(key))
                    throw new Failure("KeyMismatch", at);
                seen[idx] = true;
                Object v = read(f.type, value.get(f.name), depth + 1);
                canonical(!empty(f.type, v), at);
                value.put(f.name, v);
            }
            // Go counts encoded entries, including duplicates and unknowns.
            for (int i = 0, missing = fresh ? size : size - total; i < size && missing != 0; i++) {
                Field f = s.fields.get(i);
                if (!seen[i] && !f.type.equals("skip")) {
                    value.put(f.name, initial(f.type));
                    missing--;
                }
            }
            if (strict && s != null && s.critical)
                for (Object id : (List<?>) value.get("Critical"))
                    if ((Long) id >= s.count)
                        throw new Failure("Version", pos);
        }

        void skipMap(int depth, boolean ordinary) {
            int at = pos, n = count(Header.MAP);
            String prev = null;
            long last = 0;
            int family = 0;
            for (int i = 0; i < n; i++) {
                int k = pos, lead = peek();
                if (Header.STR.matches(lead)) {
                    if (family > 0)
                        throw new Failure("Type", k);
                    String text = string(false);
                    var match = KEY.matcher(text);
                    if (i == 0 && !ordinary && match.matches() && match.group(1) != null) {
                        pos = at;
                        record
                        (null, null, depth);
                        return;
                    }
                    if (i > 0 && prev == null)
                        throw new Failure("Type", k);
                    canonical(
                        i == 0 || Arrays.compareUnsigned(prev.getBytes(UTF_8), text.getBytes(UTF_8)) < 0,
                        k);
                    prev = text;
                } else {
                    if (prev != null)
                        throw new Failure("Type", k);
                    if (lead == 192)
                        throw new Failure("Nil", k);
                    if (lead >= 224 || lead >= 208 && lead <= 211) {
                        if (family == 2)
                            throw new Failure("Type", k);
                        family = 1;
                    } else if (lead >= 204 && lead <= 207) {
                        if (family == 1)
                            throw new Failure("Type", k);
                        family = 2;
                    }
                    long v = family == 1 ? signed(64) : uint(64);
                    canonical(i == 0 || (family == 1 ? v > last : Long.compareUnsigned(v, last) > 0), k);
                    last = v;
                }
                skipStrict(depth + 1, false);
            }
        }

        void skipStrict(int depth, boolean ordinary) {
            if (depth >= 64)
                throw new Failure("Depth", pos);
            int lead = peek();
            if (lead < 128 || lead >= 204 && lead <= 207)
                uint(64);
            else if (Header.STR.matches(lead))
                string(false);
            else if (Header.BIN.matches(lead)) {
                int n = count(Header.BIN);
                pos += n;
            } else if (Header.MAP.matches(lead))
                skipMap(depth, ordinary);
            else if (Header.ARRAY.matches(lead)) {
                int n = count(Header.ARRAY);
                for (int i = 0; i < n; i++) skipStrict(depth + 1, false);
            } else
                switch (lead) {
                    case 192 -> throw new Failure("Nil", pos);
                    case 193 -> throw new Failure("InvalidPrefix", pos);
                    case 194, 195 -> pos++;
                    case 199 -> {
                        if (b.length - pos >= 3 && b[pos + 1] == 12 && b[pos + 2] == 5)
                            time();
                        else if (b.length - pos >= 3 && b[pos + 1] == 9 && b[pos + 2] == 7)
                            duration();
                        else
                            throw new Failure("Ext", pos);
                    }
                    case 200, 201, 212, 213, 214, 215, 216 -> throw new Failure("Ext", pos);
                    default -> throw new Failure("Type", pos);
                }
        }
        void skipLenient() {
            long pending = 1;
            while (pending-- > 0) {
                int at = pos, lead = peek();
                long n = 0;
                if (Header.STR.matches(lead))
                    n = length(Header.STR);
                else if (Header.BIN.matches(lead))
                    n = length(Header.BIN);
                else if (Header.MAP.matches(lead))
                    pending += 2 * length(Header.MAP);
                else if (Header.ARRAY.matches(lead))
                    pending += length(Header.ARRAY);
                else {
                    pos++;
                    if (lead == 193)
                        throw new Failure("InvalidPrefix", at);
                    if (lead >= 199 && lead <= 201)
                        n = 1 + be(1 << (lead - 199), at);
                    if (lead == 202 || lead == 203)
                        n = 4 << (lead - 202);
                    if (lead >= 204 && lead <= 211)
                        n = 1 << (lead & 3);
                    if (lead >= 212 && lead <= 216)
                        n = 1 + (1 << (lead - 212));
                }
                require(n, at);
                pos += (int) n;
            }
        }
    }
}
