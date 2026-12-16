// SPDX-License-Identifier: Apache-2.0
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

final class LookupTest {
    private static final String AR = ServerTest.AR;
    private static final String CT = "{\"database\":\"CTDB\",\"discId\":\"j6moIJ7BQ.UbkFim8VxSJQR3110-\",\"toc\":[0,300,601],\"version\":1}";
    private static final String EMPTY = "{\"version\":1,\"database\":\"ACCURATE_RIP\",\"status\":\"NO_REFERENCE\",\"records\":[]}";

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

    static void run(Path root) throws Exception {
        identity(root);
        records(root);
        cache(root);
        failure(root);
        timeout(root);
        capabilities(root);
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
        var invalid = Arrays.asList(null, new Server.Reference(1,null,1,0,0),
            new Server.Reference(1,"0000000x",1,0,0), new Server.Reference(1,"00000000",3,0,0),
            new Server.Reference(1,"00000000",1,-1,0), new Server.Reference(1,"00000000",1,0,100001),
            new Server.Reference(4,"00000000",1,0,0), new Server.Reference(0,"00000000",2,0,0));
        var next = invalid.iterator();
        try (var server = ServerTest.start(root, disc -> new Server.Reply(disc,
                next.hasNext() ? Collections.singletonList(next.next()) :
                Collections.nCopies(1024,new Server.Reference(3,"12345678",2,Integer.MAX_VALUE,-100000))),20)) {
            for (var ref : invalid) {
                lookup(ref != null && ref.track()==0 ? CT : AR,502,"BAD_REFERENCE");
                ServerTest.now.addAndGet(60_000);
            }
            String max = lookup(AR,200,"\"status\":\"OK\"");
            check(max.length()<=128*1024 && max.split("\"track\":3").length==1025,"Android record or response limit");
        }
    }

    static void cache(Path root) throws Exception {
        var calls = new AtomicInteger();
        try (var server = ServerTest.start(root, disc -> {
            calls.incrementAndGet();
            return new Server.Reply(disc,disc.database().equals("CTDB") ?
                List.of(new Server.Reference(0,"e4271471",1,3,disc.toc().getFirst())) : List.of());
        }, 200)) {
            lookup(CT,200,"\"offset\":0");
            lookup(shifted(150),200,"\"offset\":150");
            lookup(CT.replace(",",", "),200,"\"offset\":0");
            check(calls.get()==2,"cache must use the entire parsed TOC, not ID or raw body; calls=" + calls);
            ServerTest.call("POST","lookup","unknown",CT,401,"UNAUTHORIZED");
            lookup(CT.replace("version\":1","version\":2"),400,"INVALID");
            lookup(CT.replace("601","600"),400,"INVALID");
            check(lookup(AR,200,EMPTY).equals(EMPTY),"noncanonical empty reply");
            ServerTest.now.addAndGet(59_999);
            lookup(AR,200,EMPTY);
            check(calls.get()==3,"miss not cached or invalid request forwarded");
            ServerTest.now.incrementAndGet();
            lookup(AR,200,EMPTY);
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
            if (disc.database().equals("ACCURATE_RIP")) return new Server.Reply(disc,List.of());
            return new Server.Reply(disc,switch (calls.incrementAndGet()) {
                case 1 -> throw new IllegalStateException("do not expose upstream diagnostics");
                case 2 -> null;
                case 3 -> Collections.nCopies(1025,new Server.Reference(0,"00000000",1,0,0));
                default -> List.of(new Server.Reference(0,"FFFFFFFF",1,Integer.MAX_VALUE,-100000));
            });
        }, 30)) {
            lookup(CT,503,"UPSTREAM_UNAVAILABLE");
            ServerTest.now.addAndGet(999);
            lookup(shifted(1),503,"UPSTREAM_BACKOFF");
            lookup(AR,200,EMPTY);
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
            if (disc.database().equals("CTDB") && calls.incrementAndGet()==1) {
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
                lookup(AR,200,EMPTY);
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

    static void capabilities(Path root) throws Exception {
        for (boolean enabled : List.of(false,true)) {
            try (var server = ServerTest.start(root,enabled ? q -> new Server.Reply(q,List.of()) : null,10)) {
                String mode = enabled ? "LOCAL_MOCK" : "NOT_AUTHORIZED";
                String response = ServerTest.call("GET","capabilities",ServerTest.A,"",200,"\"production\":false");
                check(response.contains("\"lookup\":{\"ACCURATE_RIP\":\"" + mode + "\",\"CTDB\":\"" + mode + "\"}"),"lookup capabilities: " + response);
            }
        }
    }
}
