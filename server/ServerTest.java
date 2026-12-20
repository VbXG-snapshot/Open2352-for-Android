// SPDX-License-Identifier: Apache-2.0
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.net.URI;
import java.net.http.*;
import java.nio.file.*;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.atomic.AtomicLong;
import static java.nio.charset.StandardCharsets.UTF_8;

public class ServerTest {
    static final String A = "a".repeat(32), B = "b".repeat(32);
    static final String CT = "{\"database\":\"CTDB\",\"discId\":\"j6moIJ7BQ.UbkFim8VxSJQR3110-\",\"toc\":[0,300,601],\"version\":1}";
    static final String LEGACY = "{\"database\":\"ACCURATE_RIP\",\"discId\":\"003-00000708-00001771-09000c03\",\"toc\":[0,300,600,900],\"version\":1}";
    static final AtomicLong now = new AtomicLong(1700000000000L);
    static final HttpClient client = HttpClient.newBuilder().proxy(HttpClient.Builder.NO_PROXY).build();
    static String base;
    static int checks;

    static String sha(String data) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data.getBytes(UTF_8)));
    }

    static HttpResponse<String> send(String method, String route, String token, String body, String... headers) throws Exception {
        String url = route.startsWith("/v2/") ? base.replace("/v1/","") + route : base + route;
        var request = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(5))
            .method(method, HttpRequest.BodyPublishers.ofString(body));
        if (token != null) request.header("Authorization", "Bearer " + token);
        if (headers.length > 0) request.headers(headers);
        return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    static String call(String method, String route, String token, String body, int code, String expected, String... headers) throws Exception {
        var response = send(method,route,token,body,headers);
        if (response.statusCode() != code || !response.body().contains(expected))
            throw new AssertionError(route + " expected " + code + " " + expected + ", got " + response);
        checks++;
        return response.body();
    }

    static String post(String path, String data, int code, String expected) throws Exception {
        return call("POST", path, A, data, code, expected);
    }

    static Server start(Path root, Server.Lookup lookup, int limit) throws Exception {
        var server = new Server(root, 0, Set.of(A,B), now::get, lookup, limit);
        base = "http://127.0.0.1:" + server.port() + "/v1/";
        return server;
    }

    static Server start(Path root, Server.Lookup lookup, int limit, CtdbSnapshot.Source snapshots) throws Exception {
        var server = new Server(root, 0, Set.of(A,B), now::get, lookup, limit, null, snapshots);
        base = "http://127.0.0.1:" + server.port() + "/v1/";
        return server;
    }

    static void lookup(Path root) throws Exception {
        try (var server = start(root, null, 5)) {
            call("POST", "lookup", "unknown", CT, 401, "UNAUTHORIZED");
            post("lookup", CT, 200, "\"status\":\"NOT_AUTHORIZED\",\"records\":[]");
            post("lookup", CT.replace("300,", "301,"), 400, "INVALID");
            post("lookup", CT.replace("300,", "601,"), 400, "INVALID");
            post("lookup", CT.replace("{", "{\"version\":1,"), 400, "INVALID");
            post("lookup", "x".repeat(17000), 413, "TOO_LARGE");
            post("lookup", CT, 429, "LIMIT");
            call("POST", "lookup", B, CT, 200, "NOT_AUTHORIZED");
            call("POST", "lookup", B, LEGACY, 400, "INVALID");
        }
        try (var server = start(root, q -> new Server.Reply(q,List.of(new Server.Reference(0,"e4271471",1,3,0))),10)) {
            post("lookup",CT,200,"\"track\":0");
            post("lookup",CT.replace("0,300,601","150,450,751"),200,"\"track\":0");
            post("lookup",CT.replace("601","600"),400,"INVALID");
            post("lookup",CT.replace("j6moIJ7BQ.UbkFim8VxSJQR3110-","VukMWWItblELRM.CEFpXxw0FlME-")
                .replace("0,300,601","0,11413,25024,45713,55220"),200,"\"track\":0");
        }
        try (var server = start(root, q -> new Server.Reply(q,List.of(new Server.Reference(1,"abcdef12",1,1,0))),10)) {
            post("lookup",CT,502,"BAD_REFERENCE");
        }
        try (var server = start(root, q -> new Server.Reply(q,List.of()), 10)) {
            post("lookup", CT, 200, "NO_REFERENCE");
            post("lookup", CT.replace("{", "{\"url\":\"x\","), 400, "INVALID");
        }
    }

    static String manifest(String job, String hash) {
        return "{\"version\":1,\"jobId\":\"" + job + "\",\"purpose\":\"CTDB_REPAIR\",\"consent\":true,\"size\":8,\"sha256\":\"" + hash + "\",\"manifestSha256\":\"" + "a".repeat(64) + "\"}";
    }

    static String session(String manifest) throws Exception {
        String result = post("uploads", manifest, 200, "UPLOADING");
        return "uploads/" + result.split("\"id\":\"")[1].split("\"")[0];
    }

    static void put(String path, int offset, String data, int code, String expected) throws Exception {
        call("PUT", path, A, data, code, expected, "Upload-Offset", "" + offset, "X-Chunk-SHA256", sha(data));
    }

    static void await(String path, String status) throws Exception {
        long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        do {
            if (call("GET", path, A, "", 200, "status").contains(status)) return;
            Thread.sleep(50);
        } while (System.nanoTime() < deadline);
        throw new AssertionError(status);
    }

    static Server startExperiment(Path root) throws Exception {
        var server = new Server(root, 0, Set.of(A,B), now::get, null, 1000, Map.of());
        base = "http://127.0.0.1:" + server.port() + "/v1/";
        return server;
    }

    static void readOnly(Path root) throws Exception {
        for (boolean mock : List.of(false,true)) {
            Path state = root.resolve(mock ? "mock-state" : "state");
            try (var s = start(state,mock ? q -> new Server.Reply(q,List.of()) : null,20)) {
                post("lookup",CT,200,mock ? "NO_REFERENCE" : "NOT_AUTHORIZED");
                post("lookup",LEGACY,400,"INVALID");
                post("uploads",manifest("disabled",sha("abcdefgh")),404,"NOT_FOUND");
                String path = "uploads/" + "a".repeat(64);
                put(path,0,"abcd",404,"NOT_FOUND");
                call("GET",path,A,"",404,"NOT_FOUND");
                call("GET",path + "/result",A,"",404,"NOT_FOUND");
                call("DELETE",path,A,"",404,"NOT_FOUND");
                post("submissions",submission(CT),404,"NOT_FOUND");
                post("submissions",submission(LEGACY),404,"NOT_FOUND");
                s.cleanup();
            }
            try (var files = Files.list(root)) {
                if (files.findAny().isPresent()) throw new AssertionError("read-only server wrote session state; mock=" + mock);
            }
        }
    }

    static String startupLog(Path state, Server.Lookup lookup) throws Exception {
        var output = new ByteArrayOutputStream();
        PrintStream previous = System.err;
        try (var capture = new PrintStream(output,true,UTF_8)) {
            System.setErr(capture);
            try (var s = start(state,lookup,20)) {
                s.cleanup();
                post("lookup",CT,200,lookup == null ? "NOT_AUTHORIZED" : "NO_REFERENCE");
            } finally {
                System.setErr(previous);
            }
        }
        return output.toString(UTF_8);
    }

    static void legacyState(Path root) throws Exception {
        Path state = root.resolve("legacy-state");
        if (!startupLog(state,null).isEmpty() || Files.exists(state)) throw new AssertionError("unexpected state on fresh install");
        Path other = Files.createDirectory(root.resolve("other-state"));
        Path unrelated = Files.writeString(other.resolve("notes.state"),"unrelated");
        if (!startupLog(other,null).isEmpty() || !Files.readString(unrelated).equals("unrelated"))
            throw new AssertionError("unrelated file treated as an upload");
        if (!startupLog(unrelated,null).contains("manual") || !Files.readString(unrelated).equals("unrelated"))
            throw new AssertionError("invalid state directory must warn without blocking queries");
        String path;
        try (var s = startExperiment(state)) {
            path = session(manifest("legacy",sha("abcdefgh")));
            put(path,0,"abcd",200,"UPLOADING");
        }
        String id = path.substring("uploads/".length());
        Path meta = state.resolve(id + ".state"), pcm = state.resolve(id + ".pcm");
        byte[] original = Files.readAllBytes(meta);
        now.addAndGet(Duration.ofHours(24).toMillis());
        String warning = startupLog(state,null);
        if (!Arrays.equals(original,Files.readAllBytes(meta)) || !Files.readString(pcm).equals("abcd"))
            throw new AssertionError("read-only startup modified an expired upload");
        if (!warning.contains("legacy") || !warning.contains("24-hour") || !warning.contains("manual") || warning.contains(id))
            throw new AssertionError("expired upload retained without a private manual maintenance warning: " + warning);

        // Simulate a crash after the final checkpoint, before the worker starts.
        var queued = new Properties();
        try (var input = Files.newInputStream(meta)) { queued.load(input); }
        queued.setProperty("status","QUEUED");
        queued.setProperty("offset","8");
        queued.setProperty("expires",Long.toString(now.get() + 60_000));
        try (var output = Files.newOutputStream(meta)) { queued.store(output,null); }
        Files.writeString(pcm,"abcdefgh");
        byte[] checkpoint = Files.readAllBytes(meta);
        if (!startupLog(state,q -> new Server.Reply(q,List.of())).contains("manual") ||
            !Arrays.equals(checkpoint,Files.readAllBytes(meta)) || !Files.readString(pcm).equals("abcdefgh"))
            throw new AssertionError("mock lookup resumed or changed a legacy job");
    }

    static void legacyLinks(Path root) throws Exception {
        Path state = Files.createDirectory(root.resolve("links"));
        Path target = Files.writeString(root.resolve("outside"),"unrelated");
        Path hardLink = Files.createLink(state.resolve("a".repeat(64) + ".pcm"),target);
        if (!startupLog(state,null).contains("manual") || !Files.isSameFile(target,hardLink) || !Files.readString(target).equals("unrelated"))
            throw new AssertionError("orphan PCM link or its target changed");
        Path link = state.resolve("b".repeat(64) + ".state");
        Path directoryLink = root.resolve("linked-state");
        Path empty = Files.createDirectory(root.resolve("empty"));
        try {
            Files.createSymbolicLink(link,target.toAbsolutePath());
            Files.createSymbolicLink(directoryLink,empty.toAbsolutePath());
        } catch (UnsupportedOperationException | FileSystemException unavailable) {
            System.out.println("SKIP symbolic links: creation unavailable (" + unavailable.getClass().getSimpleName() + ")");
            return;
        }
        // Following the directory link would silently inspect an empty directory rather than warn.
        if (!startupLog(state,null).contains("manual") || !startupLog(directoryLink,null).contains("manual") ||
            !Files.isSymbolicLink(link) || !Files.isSymbolicLink(directoryLink) || !Files.readString(target).equals("unrelated"))
            throw new AssertionError("unsafe handling of legacy links");
    }

    static void uploads(Path root) throws Exception {
        String m = manifest("job1", sha("abcdefgh"));
        String path;
        try (var s = startExperiment(root)) {
            call("GET", "capabilities", A, "",200,"\"production\":false,\"repair\":false,\"submission\":false");
            post("uploads", m.replace("true","false"),403,"CONSENT");
            post("uploads", m.replace("8,", "1073741828,"),400,"INVALID");
            path = session(m);
            if (!session(m).equals(path)) throw new AssertionError("duplicate upload");
            post("uploads", m.replace("8,", "4,"),409,"CONFLICT");
            call("GET", path, B, "", 404, "NOT_FOUND");
            call("DELETE", path, B, "", 404, "NOT_FOUND");
            call("PUT", path, B, "abcd",404,"NOT_FOUND","Upload-Offset","0","X-Chunk-SHA256",sha("abcd"));
            call("PUT", path, A, "abcd",422,"DIGEST","Upload-Offset","0","X-Chunk-SHA256",sha("bcde"));
            put(path, 1, "abcd",409,"CONFLICT");
            put(path, 0, "abcd",200,"\"offset\":4");
        }
        try (var s = startExperiment(root)) {
            call("GET", path, A, "",200,"\"offset\":4");
            put(path, 4, "efghi",409,"CONFLICT");
            put(path, 4, "efgh",200,"QUEUED");
            await(path,"NOT_AUTHORIZED");
            String bad = session(manifest("job2", sha("xxxxxxxx")));
            put(bad,0,"abcdefgh",200,"QUEUED");
            await(bad,"DIGEST_MISMATCH");
            String cancelled = session(manifest("job3", sha("abcdefgh")));
            put(cancelled,0,"abcd",200,"UPLOADING");
            call("DELETE",cancelled,A,"",200,"CANCELLED");
            put(cancelled,4,"efgh",409,"CONFLICT");
            String expired = session(manifest("job4", sha("abcdefgh")));
            put(expired,0,"abcd",200,"UPLOADING");
            now.addAndGet(Duration.ofHours(24).toMillis());
            s.cleanup();
            call("GET",expired,A,"",404,"NOT_FOUND");
            try (var files = Files.walk(root)) {
                if (files.anyMatch(f -> f.toString().endsWith(".pcm"))) throw new AssertionError("retained audio");
            }
        }
    }

    static String submission(String disc) throws Exception {
        return disc.substring(0, disc.length()-1) + ",\"key\":\"test1\",\"consent\":true,\"source\":\"ORIGINAL\",\"quality\":\"SECURE\",\"complete\":true,\"offset\":0,\"payloadSha256\":\"" + sha("payload") + "\"}";
    }

    static void submissions(Path root) throws Exception {
        String body = submission(CT);
        String legacy = submission(LEGACY);
        String result;
        try (var s = startExperiment(root)) {
            post("submissions",legacy,400,"INVALID");
            post("submissions",body.replace("CTDB","ACCURATE_RIP"),400,"INVALID");
            post("submissions",body.replace("true","false"),403,"CONSENT");
            post("submissions",body.replace("ORIGINAL","REPAIRED"),403,"INELIGIBLE");
            post("submissions",body.replace("SECURE","FAST"),403,"INELIGIBLE");
            post("submissions",body.replace("complete\":true","complete\":false"),403,"INELIGIBLE");
            post("submissions",body.replace("offset\":0","offset\":null"),400,"INVALID");
            result = post("submissions",body,200,"NOT_AUTHORIZED");
        }
        try (var s = startExperiment(root)) {
            post("submissions",legacy,400,"INVALID");
            if (!result.equals(post("submissions",body,200,"NOT_AUTHORIZED"))) throw new AssertionError("receipt");
            post("submissions",body.replace("offset\":0","offset\":1"),409,"CONFLICT");
        }
    }

    public static void main(String[] args) throws Exception {
        Path root = Files.createTempDirectory(Path.of("server/build"),"suite-");
        try {
            readOnly(root);
            lookup(root);
            LookupTest.run(root);
            uploads(root);
            submissions(root);
            legacyState(root);
            legacyLinks(root);
            System.out.println("PASS lookup, auth, read-only, legacy maintenance, limits, restart, ownership, worker, cleanup, submissions (" + checks + " HTTP checks)");
        } finally {
            client.close();
            try (var files = Files.walk(root)) {
                for (Path file : files.sorted(Comparator.reverseOrder()).toList()) Files.delete(file);
            }
        }
    }
}
