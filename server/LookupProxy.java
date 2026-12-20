// SPDX-License-Identifier: Apache-2.0
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

// Only a constructor-injected local fixture can supply records. No URL or transport fallback.
final class LookupProxy {
    private static final int CAPACITY = 32;
    private static final Duration TIMEOUT = Duration.ofSeconds(2);
    private record Answer(String json, long ttlMillis) {}
    private record Cached(String json, long expires) {}
    private static final class Channel {
        boolean busy;
        Thread draining;
        long retryAt;
        long delay = 1000;
    }

    private final Server.Lookup fixture;
    private final LongSupplier clock;
    private final LinkedHashMap<Server.Disc,Cached> cache = new LinkedHashMap<>(CAPACITY,0.75f,true);
    private final Channel channel = new Channel(), snapshotChannel = new Channel();

    LookupProxy(Server.Lookup fixture, LongSupplier clock) {
        this.fixture = fixture;
        this.clock = clock;
    }

    String capabilities() {
        String mode = fixture == null ? "NOT_AUTHORIZED" : "LOCAL_MOCK";
        return "{\"CTDB\":\"" + mode + "\"}";
    }

    String lookup(Server.Disc disc) {
        Request.require("CTDB".equals(disc.database()));
        if (fixture == null) return json(disc,"NOT_AUTHORIZED","[]");
        return run(channel,() -> validate(disc,fixture.find(disc)),() -> {
            Cached hit = cache.get(disc);
            if (hit != null && clock.getAsLong() < hit.expires) return new Answer(hit.json,0);
            cache.remove(disc);
            return null;
        },answer -> {
            cache.put(disc,new Cached(answer.json,clock.getAsLong()+answer.ttlMillis));
            if (cache.size()>CAPACITY) cache.pollFirstEntry();
        }).json;
    }

    record SnapshotReply(String version, boolean complete, String xml) {}
    SnapshotReply snapshot(CtdbSnapshot.Source source, String toc) {
        String id = Request.snapshotId(toc);
        // No v1 cache or TTL: a publication can replace counts or coverage on every call.
        return run(snapshotChannel,() -> {
            var snapshot = source.find(id);
            return new SnapshotReply(snapshot.version(),snapshot.complete(),snapshot.xml(id,toc));
        },() -> null,ignored -> {});
    }

    private <T> T run(Channel channel, Callable<T> query, Supplier<T> cached, Consumer<T> save) {
        var task = new FutureTask<>(query);
        Thread worker;
        synchronized (channel) {
            T hit = cached.get();
            if (hit != null) return hit;
            long now = clock.getAsLong();
            if (now < channel.retryAt) throw new Server.Problem(503,"UPSTREAM_BACKOFF");
            // Interrupt is cooperative: keep the slot until a timed-out worker really exits.
            if (channel.busy || channel.draining != null && channel.draining.isAlive())
                throw new Server.Problem(503,"UPSTREAM_BUSY");
            worker = Thread.startVirtualThread(task);
            channel.busy = true;
        }
        T answer = null;
        boolean rejectedSnapshot = false;
        try {
            if (!worker.join(TIMEOUT)) {
                worker.interrupt();
                throw new Server.Problem(504,"UPSTREAM_TIMEOUT");
            }
            answer = task.get();
            return answer;
        } catch (InterruptedException e) {
            worker.interrupt();
            Thread.currentThread().interrupt();
            throw new Server.Problem(503,"UPSTREAM_UNAVAILABLE");
        } catch (ExecutionException e) {
            if (e.getCause() instanceof Server.Problem p) {
                // v2 rejects one TOC's result (413/502), not the whole source (503/504).
                rejectedSnapshot = channel==snapshotChannel && (p.code==413 || p.code==502);
                if (p.code==502) throw new Server.Problem(502,"BAD_REFERENCE");
                if (channel==snapshotChannel && p.code==413) throw new Server.Problem(413,"TOO_LARGE");
            }
            throw new Server.Problem(503,"UPSTREAM_UNAVAILABLE");
        } finally {
            synchronized (channel) {
                channel.busy = false;
                channel.draining = worker.isAlive() ? worker : null;
                if (answer == null && !rejectedSnapshot) {
                    channel.retryAt = clock.getAsLong()+channel.delay;
                    channel.delay = Math.min(channel.delay*2,60_000);
                } else if (answer != null) {
                    save.accept(answer);
                    channel.retryAt = 0;
                    channel.delay = 1000;
                }
            }
        }
    }

    private static Answer validate(Server.Disc disc, Server.Reply reply) {
        if (reply == null || !disc.equals(reply.disc()) || reply.records()==null || reply.records().size()>1024)
            throw new Server.Problem(502,"BAD_REFERENCE");
        var records = new StringJoiner(",","[","]");
        for (var ref : reply.records()) {
            if (ref == null || ref.checksum() == null) throw new Server.Problem(502,"BAD_REFERENCE");
            records.add(ref.json());
        }
        boolean empty = reply.records().isEmpty();
        return new Answer(json(disc,empty ? "NO_REFERENCE" : "OK",records.toString()),empty ? 60_000 : 300_000);
    }

    private static String json(Server.Disc disc, String status, String records) {
        return "{\"version\":" + disc.version() + ",\"database\":\"" + disc.database() + "\",\"status\":\"" + status + "\",\"records\":" + records + "}";
    }
}
