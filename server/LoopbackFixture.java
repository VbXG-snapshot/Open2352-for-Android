// SPDX-License-Identifier: Apache-2.0
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HexFormat;
import java.util.Map;
import java.util.Set;

/** Test-only JVM fixture: the pinned 601-sector silent disc with a ten-sector burst. */
final class LoopbackFixture {
    private static String sha(byte[] bytes) {
        return HexFormat.of().formatHex(Server.digest().digest(bytes));
    }
    public static void main(String[] args) throws Exception {
        Path root = Path.of(args[0]);
        String token = System.getenv("OPEN2352_TEST_TOKEN");
        byte[] raw = new byte[188160];
        Path syndrome = Files.write(root.resolve("reference"), raw, java.nio.file.StandardOpenOption.CREATE_NEW);
        int size = 601 * 2352;
        var ref = new CtdbWorker.Reference(syndrome, size, 0x4d7a5233L, sha(raw), sha(new byte[size]));
        var key = new Store.Binding(Server.hash(token), args[1], args[2]);
        try (var server = new Server(root, 0, Set.of(token), System::currentTimeMillis, null, 1000, Map.of(key, ref))) {
            System.out.println(server.port());
            System.in.read(); // Parent closes stdin even on a failed test.
        }
    }
}
