import greenpack.Greenpack;
import java.util.*;

class Unit {
    static void expectError(String kind, Runnable run) {
        try {
            run.run();
        } catch (Greenpack.Failure e) {
            Test.check(e.kind.equals(kind), e.toString());
            return;
        } catch (IllegalArgumentException e) {
            if (kind.equals("encode"))
                return;
            throw e;
        }
        throw new AssertionError("expected " + kind);
    }
    static void run() {
        var maps = Mapcases.codec;
        var table = maps.zero("Table");
        var counts = new LinkedHashMap<String, Long>();
        counts.put("b", 1L);
        counts.put("a", 2L);
        table.put("Counts", counts);
        byte[] unordered = maps.encode("Table", table);
        expectError("NonCanonical", () -> maps.decodeStrict("Table", unordered));
        Test.check(
            maps.decodeStrict("Table", maps.encodeStrict("Table", table)).get("Counts").equals(counts),
            "strict order");

        var c = new Greenpack("A 3 X:X_zid00_u64:u64 S:S_zid01_str:str B:B_zid02_bin:bin");
        var v = c.zero("A");
        Test.check(Arrays.equals(c.encode("A", v), new byte[] {(byte) 128}), "empty");
        for (long n : new long[] {1, 127, 128, 255, 256, 65535, 65536, 4294967295L, 4294967296L, -1}) {
            v.put("X", n);
            Test.check(c.decodeStrict("A", c.encode("A", v)).get("X").equals(n), "u64");
        }
        for (int n : new int[] {0, 1, 31, 32, 255, 256, 65535, 65536}) {
            v.put("S", "x".repeat(n));
            v.put("B", new byte[n]);
            byte[] b = c.encode("A", v);
            var back = c.decodeStrict("A", b);
            Test.check(
                back.get("S").equals(v.get("S")) && ((byte[]) back.get("B")).length == n, "length");
            expectError("Short", () -> c.decodeStrict("A", Arrays.copyOf(b, b.length - 1)));
        }
        v.put("S", "\ud800");
        expectError("encode", () -> c.encode("A", v));
        var pair = Gocompat.codec.zero("Pair");
        pair.put("A", 256L);
        expectError("encode", () -> Gocompat.codec.encode("Pair", pair));
        var twice = Test.hex.parseHex("82ab535f7a696430315f737472a1ffab535f7a696430315f737472a178");
        Test.check(
            Gocompat.codec.decodeLenient("Pair", twice).value().get("S").equals("x"), "overwritten");
        expectError("Utf8", () -> Gocompat.codec.decodeStrict("Pair", twice));
        twice[twice.length - 1] = (byte) 255;
        expectError("Utf8", () -> Gocompat.codec.decodeLenient("Pair", twice));
        var later = new Greenpack("A 1 X:X_zid00_u64:u64");
        var old = new Greenpack("A 0");
        byte[] msg = later.encode("A", Map.of("X", 42L));
        Test.check(old.decodeStrict("A", msg).isEmpty(), "future");
        for (int lead = 0; lead <= 255; lead++) {
            msg[msg.length - 1] = (byte) lead;
            boolean accepted =
                lead < 128 || lead == 128 || lead == 144 || lead == 160 || lead == 194 || lead == 195;
            try {
                old.decodeStrict("A", msg);
                Test.check(accepted, "strict accepted " + lead);
            } catch (Greenpack.Failure expected) {
                Test.check(!accepted, "strict rejected " + lead);
            }
            try {
                old.decodeLenient("A", msg);
                Test.check(accepted || lead == 192 || lead >= 224, "lenient accepted " + lead);
            } catch (Greenpack.Failure expected) {
                Test.check(!accepted && lead != 192 && lead < 224, "lenient rejected " + lead);
            }
        }
        byte[] deep = Arrays.copyOf(msg, msg.length + 10000);
        Arrays.fill(deep, msg.length - 1, deep.length - 1, (byte) 145);
        expectError("Depth", () -> old.decodeStrict("A", deep));
        Test.check(old.decodeLenient("A", deep).consumed() == deep.length, "iterative skip");
        var times = Gocompat.codec;
        var t = times.zero("Times");
        t.put("Dur", Long.MIN_VALUE);
        t.put("At", new Greenpack.Time(Long.MIN_VALUE, 999999999));
        Test.check(times.decodeStrict("Times", times.encode("Times", t)).equals(t), "extensions");
    }
}
