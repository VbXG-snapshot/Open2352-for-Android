// SPDX-License-Identifier: Apache-2.0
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
    static final String AR = "{\"database\":\"ACCURATE_RIP\",\"discId\":\"003-00000708-00001771-09000c03\",\"toc\":[0,300,600,900],\"version\":1}";
    static final AtomicLong now = new AtomicLong(1700000000000L);
    static final HttpClient client = HttpClient.newHttpClient();
    static String base;
    static int checks;

    static String sha(String data) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data.getBytes(UTF_8)));
    }

    static String call(String method, String route, String token, String body, int code, String expected, String... headers) throws Exception {
        var request = HttpRequest.newBuilder(URI.create(base + route)).timeout(Duration.ofSeconds(5))
            .header("Authorization", "Bearer " + token).method(method, HttpRequest.BodyPublishers.ofString(body));
        if (headers.length > 0) request.headers(headers);
        var response = client.send(request.build(), HttpResponse.BodyHandlers.ofString());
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

    static void lookup(Path root) throws Exception {
        try (var server = start(root, null, 5)) {
            call("POST", "lookup", "unknown", AR, 401, "UNAUTHORIZED");
            post("lookup", AR, 200, "\"status\":\"NOT_AUTHORIZED\",\"records\":[]");
            post("lookup", AR.replace("300,", "301,"), 400, "INVALID");
            post("lookup", AR.replace("300,", "600,"), 400, "INVALID");
            post("lookup", AR.replace("{", "{\"version\":1,"), 400, "INVALID");
            post("lookup", "x".repeat(17000), 413, "TOO_LARGE");
            post("lookup", AR, 429, "LIMIT");
            call("POST", "lookup", B, AR, 200, "NOT_AUTHORIZED");
        }
        String ct = "{\"database\":\"CTDB\",\"discId\":\"j6moIJ7BQ.UbkFim8VxSJQR3110-\",\"toc\":[0,300,601],\"version\":1}";
        try (var server = start(root, q -> new Server.Reply(q,List.of(new Server.Reference(0,"e4271471",1,3,0))),10)) {
            post("lookup",ct,200,"\"track\":0");
            post("lookup",ct.replace("0,300,601","150,450,751"),200,"\"track\":0");
            post("lookup",ct.replace("601","600"),400,"INVALID");
            post("lookup",ct.replace("j6moIJ7BQ.UbkFim8VxSJQR3110-","VukMWWItblELRM.CEFpXxw0FlME-")
                .replace("0,300,601","0,11413,25024,45713,55220"),200,"\"track\":0");
        }
        try (var server = start(root, q -> new Server.Reply(q,List.of(new Server.Reference(1,"abcdef12",1,1,0))),10)) {
            post("lookup",ct,502,"BAD_REFERENCE");
        }
        try (var server = start(root, q -> new Server.Reply(q,List.of()), 10)) {
            post("lookup", AR, 200, "NO_REFERENCE");
            post("lookup", AR.replace("{", "{\"url\":\"x\","), 400, "INVALID");
        }
        try (var server = start(root, q -> new Server.Reply(q,List.of(new Server.Reference(1,"01234567",1,2,0),
                new Server.Reference(2,"abcdef01",2,3,-4))), 10)) {
            post("lookup", AR, 200, "\"status\":\"OK\",\"records\":[{\"track\":1,\"checksum\":\"01234567\",\"version\":1,\"confidence\":2,\"offset\":0},{\"track\":2");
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

    static void uploads(Path root) throws Exception {
        String m = manifest("job1", sha("abcdefgh"));
        String path;
        try (var s = start(root, null, 1000)) {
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
        try (var s = start(root, null, 1000)) {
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

    static void submissions(Path root) throws Exception {
        String body = AR.substring(0, AR.length()-1) + ",\"key\":\"test1\",\"consent\":true,\"source\":\"ORIGINAL\",\"quality\":\"SECURE\",\"complete\":true,\"offset\":0,\"payloadSha256\":\"" + sha("payload") + "\"}";
        String result;
        try (var s = start(root,null,100)) {
            post("submissions",body.replace("true","false"),403,"CONSENT");
            post("submissions",body.replace("ORIGINAL","REPAIRED"),403,"INELIGIBLE");
            post("submissions",body.replace("SECURE","FAST"),403,"INELIGIBLE");
            post("submissions",body.replace("complete\":true","complete\":false"),403,"INELIGIBLE");
            post("submissions",body.replace("offset\":0","offset\":null"),400,"INVALID");
            result = post("submissions",body,200,"NOT_AUTHORIZED");
        }
        try (var s = start(root,null,100)) {
            if (!result.equals(post("submissions",body,200,"NOT_AUTHORIZED"))) throw new AssertionError("receipt");
            post("submissions",body.replace("offset\":0","offset\":1"),409,"CONFLICT");
        }
    }

    public static void main(String[] args) throws Exception {
        Path root = Files.createTempDirectory(Path.of("server/build"),"suite-");
        try {
            lookup(root);
            LookupTest.run(root);
            uploads(root);
            submissions(root);
            System.out.println("PASS lookup, limits, restart, ownership, worker, cleanup, submissions (" + checks + " HTTP checks)");
        } finally {
            client.close();
            try (var files = Files.walk(root)) {
                for (Path file : files.sorted(Comparator.reverseOrder()).toList()) Files.delete(file);
            }
        }
    }
}
