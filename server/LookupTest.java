// SPDX-License-Identifier: Apache-2.0
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

final class LookupTest {
    private static final String CT = ServerTest.CT;
    private static final String EMPTY = "{\"version\":1,\"database\":\"CTDB\",\"status\":\"NO_REFERENCE\",\"records\":[]}";

    // CTDB IDs are relative to the first track. All shifts have the same ID.
    private static String shifted(int n) {
        return CT.replace("0,300,601",n + "," + (300+n) + "," + (601+n));
    }
    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }
    private static String lookup(String body, int code, String expected) throws Exception {
        return ServerTest.post("lookup",body,code,expected);
    }

    private static final String V2 = "/v2/ctdb?toc=0:300:601";
    private static final String OTHER_V2 = "/v2/ctdb?toc=0:300:602";

    private static CtdbSnapshot otherDisc(String id) {
        return new CtdbSnapshot("other",true,id,List.of(
            new CtdbSnapshot.Entry(42,"0:300:602",0,1,null,null,null,null)));
    }

    static void unconfiguredV2(Path root) throws Exception {
        var calls = new AtomicInteger();
        Path state = root.resolve("disabled-v2");
        Server.Lookup legacy = disc -> {
            calls.incrementAndGet();
            return new Server.Reply(disc,List.of(new Server.Reference(0,"e4271471",1,68,0)));
        };
        for (boolean v1 : List.of(false,true)) {
            try (var server = ServerTest.start(state,v1 ? legacy : null,20)) {
                ServerTest.call("GET",V2,null,"",401,"UNAUTHORIZED");
                ServerTest.call("GET",V2,ServerTest.A,"",403,"\"version\":2,\"status\":\"NOT_AUTHORIZED\"");
                ServerTest.call("POST",V2,ServerTest.A,CT,405,"METHOD");
                ServerTest.call("GET","/v2/recovery",ServerTest.A,"",404,"NOT_FOUND");
                ServerTest.post("/v2/uploads",CT,404,"NOT_FOUND");
                ServerTest.post("/v2/submissions",CT,404,"NOT_FOUND");
                check(calls.get()==0,"v2 reached a v1 fixture");
            }
        }
        try (var server = new Server(state,0,Set.of(ServerTest.A),ServerTest.now::get,null,10,Map.of(),
                id -> new CtdbSnapshot("demo",true,id,List.of()))) {
            throw new AssertionError("read-only v2 enabled alongside writable experiment");
        } catch (IllegalArgumentException expected) {
            check(Files.notExists(state),"disabled v2 created state");
        }
    }

    private static final String TOC = "0:300:601", TOCID = "j6moIJ7BQ.UbkFim8VxSJQR3110-";
    private static final String XML = "<ctdb xmlns=\"http://db.cuetools.net/ns/mmd-1.0#\">";

    private static String xml(String route, String snapshot, boolean complete) throws Exception {
        var response = ServerTest.send("GET",route,ServerTest.A,"");
        check(response.statusCode()==200,"expected XML, got " + response.statusCode() + " " + response.body());
        var headers = response.headers();
        check(headers.allValues("Content-Type").equals(List.of("application/xml; charset=utf-8")) &&
            headers.allValues("Cache-Control").equals(List.of("no-store")) &&
            headers.allValues("X-Open2352-Protocol").equals(List.of("2")) &&
            headers.allValues("X-Open2352-Snapshot").equals(List.of(snapshot)) &&
            headers.allValues("X-Open2352-Complete").equals(List.of(Boolean.toString(complete))) &&
            headers.allValues("Content-Length").equals(List.of(Integer.toString(response.body().length()))) &&
            headers.allValues("Location").isEmpty() && headers.allValues("Content-Encoding").isEmpty(),"bad headers: " + headers);
        ServerTest.checks++;
        return response.body();
    }

    static void requestsV2(Path root) throws Exception {
        var calls = new AtomicInteger();
        CtdbSnapshot.Source source = id -> {
            calls.incrementAndGet();
            return new CtdbSnapshot("a",true,id,List.of());
        };
        try (var server = ServerTest.start(root,null,40,source)) {
            rejectedCredentials("GET",V2,"");
            for (String method : List.of("POST","PUT","DELETE","PATCH"))
                ServerTest.call(method,V2,ServerTest.A,CT,405,"METHOD");
            ServerTest.call("GET",V2,ServerTest.A,CT,413,"TOO_LARGE");
            for (String suffix : List.of("","?","?toc=","?toc=0","?toc=0:0","?toc=0:1:","?toc=00:1","?toc=0:01",
                    "?toc=0:300:300","?toc=0:300:299","?toc=150:450:751","?toc=0:+1","?toc=0:-1","?toc=0:450001",
                    "?toc=0:9999999999","?toc=0:1%3A2","?toc=0:%31","?toc=0:%EF%BC%91","?toc=0:1&toc=0:1",
                    "?toc=0:1&discId=x","?toc=0:1&version=1","?toc=0:1&url=https://invalid.test/","?toc=https://invalid.test/"))
                ServerTest.call("GET","/v2/ctdb" + suffix,ServerTest.A,"",400,"INVALID");
            ServerTest.call("GET","/v2/ctdb?toc=" + "1".repeat(1000),ServerTest.A,"",413,"TOO_LARGE");
            String tracks = java.util.stream.IntStream.range(0,99).mapToObj(Integer::toString)
                .collect(java.util.stream.Collectors.joining(":"));
            ServerTest.call("GET","/v2/ctdb?toc=" + tracks + ":99:100",ServerTest.A,"",400,"INVALID");
            check(calls.get()==0,"untrusted request reached snapshot");
            check(xml("/v2/ctdb?toc=" + tracks + ":450000","a",true).equals(XML + "</ctdb>"),"complete mirror miss");
            xml("/v2/ctdb?toc=0:1","a",true);
            check(calls.get()==2,"valid min/max layout not looked up");
        }
        try (var server = ServerTest.start(root,null,1,source)) {
            lookup(CT,200,"NOT_AUTHORIZED");
            ServerTest.call("GET",V2,ServerTest.A,"",429,"LIMIT");
            ServerTest.call("GET",V2,ServerTest.B,"",200,"</ctdb>");
            check(calls.get()==3,"v2 did not share v1 auth quota");
        }
    }

    static void snapshotV2(Path root) throws Exception {
        Path state = root.resolve("readonly-v2");
        var first = new CtdbSnapshot.Entry(17,TOC,0xe4271471,68,List.of(0x01234567,-1),null,null,null);
        var second = new CtdbSnapshot.Entry(18,TOC,0xe4271471,8,null,null,null,null);
        var calls = new AtomicInteger();
        try (var server = ServerTest.start(state,disc -> new Server.Reply(disc,List.of()),20,id -> {
            check(id.equals(TOCID),"fixture must receive the canonical TOCID");
            return switch (calls.incrementAndGet()) {
                case 1 -> new CtdbSnapshot("demo-1",true,id,List.of(first,second,first));
                case 2 -> new CtdbSnapshot("demo-2",false,id,List.of(new CtdbSnapshot.Entry(17,TOC,0xe4271471,69,
                    null,5880,8,"AAAAAAAAAAAAAAAAAAAAAA==")));
                default -> new CtdbSnapshot("demo-3",false,id,List.of());
            };
        })) {
            lookup(CT,200,EMPTY);
            String body = xml(V2,"demo-1",true);
            check(body.equals(XML + "<entry id=\"17\" toc=\"0:300:601\" crc32=\"e4271471\" confidence=\"68\" trackcrcs=\"01234567 ffffffff\"/>" +
                "<entry id=\"18\" toc=\"0:300:601\" crc32=\"e4271471\" confidence=\"8\"/></ctdb>"),"wrong 68/76 and 8/76 fixture: " + body);
            check(xml(V2,"demo-2",false).equals(XML + "<entry id=\"17\" toc=\"0:300:601\" crc32=\"e4271471\" confidence=\"69\" " +
                "stride=\"5880\" npar=\"8\" syndrome=\"AAAAAAAAAAAAAAAAAAAAAA==\"/></ctdb>"),"stale snapshot or lost evidence");
            check(xml(V2,"demo-3",false).equals(XML + "</ctdb>"),"partial mirror miss");
            lookup(CT,200,EMPTY);
            ServerTest.post("uploads",CT,404,"NOT_FOUND");
            ServerTest.post("submissions",CT,404,"NOT_FOUND");
            check(calls.get()==3,"unexpected snapshot access");
        }
        check(Files.notExists(state),"snapshot route wrote state");
    }

    private static void errorV2(String route, int code, String status) throws Exception {
        var response = ServerTest.send("GET",route,ServerTest.A,"");
        check(response.statusCode()==code && response.body().equals(Server.status(2,status)) &&
            response.headers().allValues("Cache-Control").equals(List.of("no-store")) &&
            response.headers().allValues("X-Open2352-Snapshot").isEmpty() &&
            response.headers().allValues("X-Open2352-Complete").isEmpty(),
            "expected " + code + " " + status + ", got " + response.statusCode() + " (length " + response.body().length() + ")");
        ServerTest.checks++;
    }

    static void invalidV2(Path root) throws Exception {
        var valid = new CtdbSnapshot.Entry(17,TOC,0,1,null,null,null,null);
        var bad = List.<CtdbSnapshot.Source>of(
            id -> new CtdbSnapshot("a",true,"other",List.of()),
            id -> new CtdbSnapshot("",true,id,List.of()),
            id -> new CtdbSnapshot("a".repeat(65),true,id,List.of()),
            id -> new CtdbSnapshot("a\r\nX-Bad: 1",true,id,List.of()),
            id -> new CtdbSnapshot("a",true,id,List.of(valid,new CtdbSnapshot.Entry(17,TOC,0,2,null,null,null,null))),
            id -> new CtdbSnapshot("a",true,id,List.of(valid,new CtdbSnapshot.Entry(17,TOC,0,1,List.of(0,1),null,null,null))));
        var next = bad.iterator();
        try (var server = ServerTest.start(root,null,20,id -> TOCID.equals(id) ? next.next().find(id) : otherDisc(id))) {
            for (var ignored : bad) {
                errorV2(V2,502,"BAD_REFERENCE");
                ServerTest.call("GET",OTHER_V2,ServerTest.B,"",200,"<entry id=\"42\"");
            }
        }
        var entries = List.of(
            new CtdbSnapshot.Entry(18,"150:450:751",0,1,null,null,null,null), // same relative TOCID
            new CtdbSnapshot.Entry(18,"0:601",0,1,null,null,null,null),
            new CtdbSnapshot.Entry(18,"0:300:602",0,1,null,null,null,null),
            new CtdbSnapshot.Entry(0,TOC,0,1,null,null,null,null),
            new CtdbSnapshot.Entry(18,TOC,0,0,null,null,null,null),
            new CtdbSnapshot.Entry(18,TOC,0,1,List.of(0),null,null,null),
            new CtdbSnapshot.Entry(18,TOC,0,1,List.of(0,1,2),null,null,null),
            new CtdbSnapshot.Entry(18,TOC,0,1,null,0,null,null),
            new CtdbSnapshot.Entry(18,TOC,0,1,null,null,-1,null),
            new CtdbSnapshot.Entry(18,TOC,0,1,null,null,null,"AAA="),
            new CtdbSnapshot.Entry(18,TOC,0,1,null,null,1,"AAB="), // noncanonical padding bits
            new CtdbSnapshot.Entry(18,TOC,0,1,null,null,1,"\" hasparity=\"x"),
            new CtdbSnapshot.Entry(18,TOC,0,1,null,null,Integer.MAX_VALUE,"AAA="));
        var rows = entries.iterator();
        try (var server = ServerTest.start(root,null,20,id -> TOCID.equals(id) ?
                new CtdbSnapshot("a",false,id,List.of(valid,rows.next())) : otherDisc(id))) {
            for (var ignored : entries) errorV2(V2,502,"BAD_REFERENCE");
            xml(OTHER_V2,"other",true);
        }
    }

    static void limitsV2(Path root) throws Exception {
        String version = "a_B-0.Z1".repeat(8);
        var calls = new AtomicInteger();
        try (var server = ServerTest.start(root,null,10,id -> {
            if (!TOCID.equals(id)) return otherDisc(id);
            int n = calls.incrementAndGet();
            var records = new ArrayList<CtdbSnapshot.Entry>();
            for (int i=0; i<254+n; i++) records.add(new CtdbSnapshot.Entry(Long.MAX_VALUE-i,TOC,Integer.MIN_VALUE,
                Integer.MAX_VALUE,List.of(0,Integer.MAX_VALUE),null,64,Base64.getEncoder().encodeToString(new byte[128])));
            return new CtdbSnapshot(version,true,id,records);
        })) {
            for (int n : List.of(255,256)) {
                String body = xml(V2,version,true);
                check(body.split("<entry ").length==n+1 && body.contains("crc32=\"80000000\"") &&
                    body.contains("trackcrcs=\"00000000 7fffffff\""),"wrong signed CRC or count");
            }
            errorV2(V2,413,"TOO_LARGE");
            xml(OTHER_V2,"other",true);
            errorV2(V2,413,"TOO_LARGE");
            errorV2(V2,413,"TOO_LARGE");
            ServerTest.call("GET",OTHER_V2,ServerTest.B,"",200,"<entry id=\"42\"");
        }
        try (var server = ServerTest.start(root,null,10,id -> new CtdbSnapshot(version,true,id,List.of(
                new CtdbSnapshot.Entry(1,TOC,0,1,null,5880,65,Base64.getEncoder().encodeToString(new byte[130])))))) {
            errorV2(V2,413,"TOO_LARGE");
        }
        String toc = "0:" + java.util.stream.IntStream.range(100000,100099).mapToObj(Integer::toString)
            .collect(java.util.stream.Collectors.joining(":"));
        var width = new AtomicInteger(4);
        try (var server = ServerTest.start(root,null,10,id -> {
            if (TOCID.equals(id)) return new CtdbSnapshot("healthy",true,id,List.of());
            // 237 maximal TOCs and 99 CRCs each. Vary only the final confidence by one digit.
            var records = new ArrayList<CtdbSnapshot.Entry>();
            for (int i=1; i<=237; i++) records.add(new CtdbSnapshot.Entry(i,toc,-1,
                i <= 167 ? Integer.MAX_VALUE : i < 237 ? 1 : Integer.parseInt("1".repeat(width.getAndIncrement())),
                Collections.nCopies(99,0),null,null,null));
            return new CtdbSnapshot(version,true,id,records);
        })) {
            String route = "/v2/ctdb?toc=" + toc;
            for (int length : List.of(384*1024-1,384*1024))
                check(xml(route,version,true).length()==length,"incorrect boundary fixture");
            errorV2(route,413,"TOO_LARGE");
            errorV2(route,413,"TOO_LARGE");
            xml(V2,"healthy",true);
        }
    }

    static void failuresV2(Path root) throws Exception {
        var calls = new AtomicInteger();
        try (var server = ServerTest.start(root,null,20,id -> switch (calls.incrementAndGet()) {
            case 1 -> throw new IllegalStateException("publishing");
            case 2 -> throw new java.io.IOException("locked");
            case 3 -> throw new java.io.IOException("damaged");
            case 4 -> throw new java.nio.file.NoSuchFileException("missing");
            case 5 -> throw new java.nio.file.AccessDeniedException("private");
            case 6 -> throw new IllegalArgumentException("incompatible schema");
            case 7 -> null;
            default -> new CtdbSnapshot("restored",true,id,List.of());
        })) {
            for (int n=0; n<7; n++) {
                errorV2(V2,503,"UPSTREAM_UNAVAILABLE");
                ServerTest.now.addAndGet(Math.min(1000L << n,60_000)-1);
                errorV2(OTHER_V2,503,"UPSTREAM_BACKOFF");
                ServerTest.now.incrementAndGet();
            }
            xml(V2,"restored",true);
            check(calls.get()==8,"unexpected retry or stale response");
        }
        var release = new CountDownLatch(1);
        var started = new CompletableFuture<Thread>();
        try (var server = ServerTest.start(root,disc -> new Server.Reply(disc,List.of()),10,id -> {
            if (!TOCID.equals(id)) return otherDisc(id);
            started.complete(Thread.currentThread());
            try { release.await(4,TimeUnit.SECONDS); }
            catch (InterruptedException e) { release.await(4,TimeUnit.SECONDS); }
            return new CtdbSnapshot("late",true,id,List.of());
        })) {
            var first = new FutureTask<>(() -> ServerTest.call("GET",V2,ServerTest.A,"",504,"UPSTREAM_TIMEOUT"));
            Thread.startVirtualThread(first);
            try {
                Thread active = started.get(2,TimeUnit.SECONDS);
                lookup(CT,200,EMPTY); // v1 remains independent of the blocked snapshot
                errorV2(OTHER_V2,503,"UPSTREAM_BUSY");
                first.get(4,TimeUnit.SECONDS);
                errorV2(OTHER_V2,503,"UPSTREAM_BACKOFF");
                ServerTest.now.addAndGet(1000);
                errorV2(OTHER_V2,503,"UPSTREAM_BUSY"); // still draining after backoff
                release.countDown();
                active.join(1000);
                xml(OTHER_V2,"other",true);
            } finally { release.countDown(); }
        }
    }

    static void run(Path root) throws Exception {
        failuresV2(root);
        invalidV2(root);
        limitsV2(root);
        unconfiguredV2(root);
        requestsV2(root);
        snapshotV2(root);
        rejectedRequests(root);
        rejectLegacyDisc();
        identity(root);
        records(root);
        multipleRecords(root);
        cache(root);
        failure(root);
        timeout(root);
        capabilities(root);
    }

    static void rejectedRequests(Path root) throws Exception {
        var calls = new AtomicInteger();
        try (var server = ServerTest.start(root, disc -> {
            calls.incrementAndGet();
            return new Server.Reply(disc,List.of());
        },20)) {
            lookup(ServerTest.LEGACY,400,"INVALID");
            lookup(CT.replace("CTDB","ACCURATE_RIP"),400,"INVALID");
            lookup(CT.replace("CTDB","OTHER"),400,"INVALID");
            lookup(CT.replace("{","{\"database\":\"ACCURATE_RIP\","),400,"INVALID");
            lookup(CT.replace("601","600"),400,"INVALID");
            lookup(CT.replace("0,300,601","0,0,601"),400,"INVALID");
            check(calls.get()==0,"rejected request reached the fixture");
            lookup(CT,200,EMPTY);
            lookup(ServerTest.LEGACY,400,"INVALID");
            lookup(CT.replace("CTDB","ACCURATE_RIP"),400,"INVALID");
            lookup(CT,200,EMPTY);
            check(calls.get()==1,"legacy replay reached the fixture or disturbed the CTDB cache");
        }
    }

    static void rejectLegacyDisc() {
        var calls = new AtomicInteger();
        Server.Lookup fixture = disc -> {
            calls.incrementAndGet();
            return new Server.Reply(disc,List.of());
        };
        var legacy = new Server.Disc(1,"ACCURATE_RIP","j6moIJ7BQ.UbkFim8VxSJQR3110-",List.of(0,300,601));
        for (var proxy : List.of(new LookupProxy(fixture,ServerTest.now::get),new LookupProxy(null,ServerTest.now::get))) {
            try {
                proxy.lookup(legacy);
                throw new AssertionError("legacy disc reached lookup; fixture calls=" + calls);
            } catch (IllegalArgumentException expected) {
                check(calls.get()==0,"legacy disc reached the fixture before rejection");
            }
        }
    }

    static void identity(Path root) throws Exception {
        for (var wrong : List.of(new Server.Disc(2,"CTDB","j6moIJ7BQ.UbkFim8VxSJQR3110-",List.of(0,300,601)),
                new Server.Disc(1,"ACCURATE_RIP","j6moIJ7BQ.UbkFim8VxSJQR3110-",List.of(0,300,601)),
                new Server.Disc(1,"CTDB","wrong",List.of(0,300,601)),
                new Server.Disc(1,"CTDB","j6moIJ7BQ.UbkFim8VxSJQR3110-",List.of(150,450,751)))) {
            try (var server = ServerTest.start(root, disc -> new Server.Reply(wrong,List.of()),10)) {
                lookup(CT,502,"BAD_REFERENCE");
            }
        }
    }

    static void records(Path root) throws Exception {
        var invalid = Arrays.asList(null, new Server.Reference(0,null,1,0,0),
            new Server.Reference(0,"0000000x",1,0,0), new Server.Reference(0,"-1",1,0,0),
            new Server.Reference(0,"00000000",1,-1,0), new Server.Reference(0,"00000000",1,0,100001),
            new Server.Reference(0,"00000000",1,0,Integer.MIN_VALUE), new Server.Reference(0,"00000000",0,0,0),
            new Server.Reference(1,"00000000",1,0,0), new Server.Reference(0,"00000000",2,0,0));
        var valid = new Server.Reference(0,"12345678",1,Integer.MAX_VALUE,-100000);
        var next = invalid.iterator();
        try (var server = ServerTest.start(root, disc -> new Server.Reply(disc,
                next.hasNext() ? Arrays.asList(valid,next.next()) : Collections.nCopies(1024,valid)),20)) {
            for (var ref : invalid) {
                check(lookup(CT,502,"BAD_REFERENCE").equals(Server.status("BAD_REFERENCE")),"partial result leaked: " + ref);
                ServerTest.now.addAndGet(60_000);
            }
            String max = lookup(CT,200,"\"status\":\"OK\"");
            check(max.length()<=128*1024 && max.split("\"track\":0").length==1025,"Android record or response limit");
        }
    }

    static void multipleRecords(Path root) throws Exception {
        // v1 only carries eight hex digits, not a signed number or a source record ID.
        var hex = HexFormat.of();
        var calls = new AtomicInteger();
        try (var server = ServerTest.start(root, disc -> new Server.Reply(disc,List.of(
                new Server.Reference(0,hex.toHexDigits(Integer.MIN_VALUE),1,calls.incrementAndGet(),0),
                new Server.Reference(0,hex.toHexDigits(Integer.MIN_VALUE),1,7,-1),
                new Server.Reference(0,hex.toHexDigits(-1),1,0,100000),
                new Server.Reference(0,hex.toHexDigits(0),1,3,1),
                new Server.Reference(0,hex.toHexDigits(Integer.MAX_VALUE),1,9,0))),10)) {
            String expected = "{\"version\":1,\"database\":\"CTDB\",\"status\":\"OK\",\"records\":[" +
                "{\"track\":0,\"checksum\":\"80000000\",\"version\":1,\"confidence\":1,\"offset\":0}," +
                "{\"track\":0,\"checksum\":\"80000000\",\"version\":1,\"confidence\":7,\"offset\":-1}," +
                "{\"track\":0,\"checksum\":\"ffffffff\",\"version\":1,\"confidence\":0,\"offset\":100000}," +
                "{\"track\":0,\"checksum\":\"00000000\",\"version\":1,\"confidence\":3,\"offset\":1}," +
                "{\"track\":0,\"checksum\":\"7fffffff\",\"version\":1,\"confidence\":9,\"offset\":0}]}";
            lookup(CT,200,expected);
            lookup(CT,200,expected);
            ServerTest.now.addAndGet(300_000);
            lookup(CT,200,expected.replace("\"confidence\":1,","\"confidence\":2,"));
            check(calls.get()==2,"confidence refresh must follow the positive TTL");
        }
    }

    static void cache(Path root) throws Exception {
        var calls = new AtomicInteger();
        try (var server = ServerTest.start(root, disc -> {
            calls.incrementAndGet();
            int start = disc.toc().getFirst();
            return new Server.Reply(disc,start == 75 ? List.of() : List.of(new Server.Reference(0,"e4271471",1,3,start)));
        }, 200)) {
            lookup(CT,200,"\"offset\":0");
            lookup(shifted(150),200,"\"offset\":150");
            lookup(CT.replace(",",", "),200,"\"offset\":0");
            check(calls.get()==2,"cache must use the entire parsed TOC, not ID or raw body; calls=" + calls);
            ServerTest.call("POST","lookup","unknown",CT,401,"UNAUTHORIZED");
            lookup(CT.replace("version\":1","version\":2"),400,"INVALID");
            lookup(CT.replace("601","600"),400,"INVALID");
            check(lookup(shifted(75),200,EMPTY).equals(EMPTY),"noncanonical empty reply");
            ServerTest.now.addAndGet(59_999);
            lookup(shifted(75),200,EMPTY);
            check(calls.get()==3,"miss not cached or invalid request forwarded");
            ServerTest.now.incrementAndGet();
            lookup(shifted(75),200,EMPTY);
            check(calls.get()==4,"negative cache did not expire");
            ServerTest.now.addAndGet(239_999);
            lookup(CT,200,"\"offset\":0");
            check(calls.get()==4,"positive cache expired early");
            ServerTest.now.incrementAndGet();
            lookup(CT,200,"\"offset\":0");
            check(calls.get()==5,"positive TTL must not slide on hit");
            for (int i=1; i<=32; i++) lookup(shifted(i),200,"\"offset\":" + i + "}");
            lookup(CT,200,"\"offset\":0");
            check(calls.get()==38,"cache not bounded to 32 layouts");
        }
    }

    static void failure(Path root) throws Exception {
        var calls = new AtomicInteger();
        try (var server = ServerTest.start(root, disc -> {
            if (disc.toc().getFirst()==150) return new Server.Reply(disc,List.of());
            return new Server.Reply(disc,switch (calls.incrementAndGet()) {
                case 1 -> throw new IllegalStateException("do not expose upstream diagnostics");
                case 2 -> null;
                case 3 -> Collections.nCopies(1025,new Server.Reference(0,"00000000",1,0,0));
                default -> List.of(new Server.Reference(0,"FFFFFFFF",1,Integer.MAX_VALUE,-100000));
            });
        }, 30)) {
            lookup(shifted(150),200,EMPTY);
            check(lookup(CT,503,"UPSTREAM_UNAVAILABLE").equals(Server.status("UPSTREAM_UNAVAILABLE")),"fixture diagnostics leaked");
            ServerTest.now.addAndGet(999);
            lookup(shifted(1),503,"UPSTREAM_BACKOFF");
            lookup(shifted(150),200,EMPTY);
            lookup(ServerTest.LEGACY,400,"INVALID");
            ServerTest.now.incrementAndGet();
            lookup(CT,502,"BAD_REFERENCE");
            ServerTest.now.addAndGet(1999);
            lookup(CT,503,"UPSTREAM_BACKOFF");
            ServerTest.now.incrementAndGet();
            lookup(CT,502,"BAD_REFERENCE");
            ServerTest.now.addAndGet(4000);
            String canonical = "{\"version\":1,\"database\":\"CTDB\",\"status\":\"OK\",\"records\":[{\"track\":0,\"checksum\":\"FFFFFFFF\",\"version\":1,\"confidence\":2147483647,\"offset\":-100000}]}";
            check(lookup(CT,200,canonical).equals(canonical) && calls.get()==4,"unexpected retry or noncanonical reply");
        }
    }

    static void timeout(Path root) throws Exception {
        var release = new CountDownLatch(1);
        var interrupted = new CountDownLatch(1);
        var calls = new AtomicInteger();
        var worker = new CompletableFuture<Thread>();
        try (var server = ServerTest.start(root, disc -> {
            if (calls.incrementAndGet()==1) {
                worker.complete(Thread.currentThread());
                try { release.await(4,TimeUnit.SECONDS); }
                catch (InterruptedException e) {
                    interrupted.countDown();
                    // A timed-out adapter may still be unwinding after backoff expires.
                    release.await(4,TimeUnit.SECONDS);
                }
            }
            return new Server.Reply(disc,List.of());
        },30)) {
            var first = new FutureTask<>(() -> lookup(CT,504,"UPSTREAM_TIMEOUT"));
            Thread.startVirtualThread(first);
            try {
                Thread active = worker.get(2,TimeUnit.SECONDS);
                lookup(shifted(1),503,"UPSTREAM_BUSY");
                lookup(ServerTest.LEGACY,400,"INVALID");
                first.get(4,TimeUnit.SECONDS);
                check(interrupted.await(1,TimeUnit.SECONDS),"timeout did not cancel upstream");
                lookup(CT,503,"UPSTREAM_BACKOFF");
                ServerTest.now.addAndGet(1000);
                lookup(CT,503,"UPSTREAM_BUSY");
                release.countDown();
                active.join(1000);
                lookup(CT,200,"NO_REFERENCE");
                check(calls.get()==2,"late result was cached or excess calls were admitted");
            } finally { release.countDown(); }
        }
    }

    static void rejectedCredentials(String method, String route, String body) throws Exception {
        denied(method,route,body,List.of());
        denied(method,route,body,List.of("Bearer unknown"));
        denied(method,route,body,List.of("Basic " + ServerTest.A));
        denied(method,route,body,List.of("Bearer " + ServerTest.A,"Bearer " + ServerTest.B));
    }

    static void denied(String method, String route, String body, List<String> credentials) throws Exception {
        String[] headers = new String[credentials.size()*2];
        for (int i=0; i<credentials.size(); i++) {
            headers[2*i] = "Authorization";
            headers[2*i+1] = credentials.get(i);
        }
        var response = ServerTest.send(method,route,null,body,headers);
        check(response.request().headers().allValues("Authorization").equals(credentials),"wrong test authorization headers");
        int version = route.startsWith("/v2/") ? 2 : 1;
        check(response.statusCode()==401 && response.body().equals("{\"version\":" + version + ",\"status\":\"UNAUTHORIZED\"}") &&
            response.headers().allValues("WWW-Authenticate").equals(List.of("Bearer")),"unexpected authentication reply on " + route);
        ServerTest.checks++;
    }

    static void capabilities(Path root) throws Exception {
        for (boolean enabled : List.of(false,true)) {
            var calls = new AtomicInteger();
            Server.Lookup fixture = q -> {
                calls.incrementAndGet();
                return new Server.Reply(q,List.of());
            };
            Path state = root.resolve(enabled ? "mock-capabilities" : "offline-capabilities");
            try (var server = ServerTest.start(state,enabled ? fixture : null,20)) {
                rejectedCredentials("GET","capabilities","");
                rejectedCredentials("POST","lookup",CT);
                String mode = enabled ? "LOCAL_MOCK" : "NOT_AUTHORIZED";
                String response = ServerTest.call("GET","capabilities",ServerTest.A,"",200,"\"production\":false,\"repair\":false,\"submission\":false");
                check(response.contains("\"lookup\":{\"CTDB\":\"" + mode + "\"}") && !response.contains("ACCURATE_RIP"),
                    "expected CTDB-only capabilities: " + response);
                check(calls.get()==0,"authentication or discovery reached the fixture");
                lookup(CT,200,enabled ? EMPTY : "NOT_AUTHORIZED");
                rejectedCredentials("POST","lookup",CT);
                check(calls.get()==(enabled ? 1 : 0),"unexpected fixture access");
            }
            check(Files.notExists(state),"authentication or discovery created session state");
        }
    }
}
