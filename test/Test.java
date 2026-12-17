import greenpack.Greenpack;
import java.io.*;
import java.util.*;

public class Test {
    static final HexFormat hex = HexFormat.of();
    static void check(boolean condition, String message) {
        if (!condition)
            throw new AssertionError(message);
    }
    static void vector(String line) {
        String[] parts = line.split("\\|");
        String[] row = parts[0].split(" ", 3);
        var codec = row[0].startsWith("mapcases.") ? Mapcases.codec : row[0].startsWith("gocompat.") ? Gocompat.codec : Deleg3.codec;
        String name = row[0].split("\\.")[1];
        byte[] input = hex.parseHex(row[1]);
        String want = row.length == 2 ? "ok 0 " + row[1] : row[2];
        String got;
        try {
            var result = codec.decodeLenient(name, input);
            got = "ok " + (input.length - result.consumed()) + " "
                + hex.formatHex(codec.encodeStrict(name, result.value()));
        } catch (Greenpack.Failure e) {
            got = e.kind.equals("Utf8") ? "utf8" : "err";
        }
        check(want.equals(got), name + " lenient wanted " + want + " got " + got);
        try {
            byte[] re = codec.encodeStrict(name, codec.decodeStrict(name, input));
            got = Arrays.equals(input, re) ? "ok =" : "ok " + hex.formatHex(re);
        } catch (Greenpack.Failure e) {
            got = "err " + e.kind + " " + e.offset;
        }
        check(parts[1].equals(got), name + " strict wanted " + parts[1] + " got " + got);
    }
    public static void main(String[] args) throws IOException {
        Unit.run();
        var in = new BufferedReader(new InputStreamReader(System.in));
        int n = 0;
        for (String line; (line = in.readLine()) != null;) {
            n++;
            try {
                vector(line);
            } catch (AssertionError e) {
                throw new AssertionError("row " + n, e);
            }
        }
        check(n == (args.length == 0 ? 32034 : Integer.parseInt(args[0])), "incomplete vectors");
        System.out.println(n + " inputs passed both modes");
    }
}
