// SPDX-License-Identifier: Apache-2.0
import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.LongSupplier;
import static java.nio.file.StandardCopyOption.*;

final class Store implements AutoCloseable {
    private static final long DAY = TimeUnit.DAYS.toMillis(1);
    private final Path root;
    private final LongSupplier clock;
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final Set<String> scheduled = new HashSet<>();
    private final Map<String,Process> running = new HashMap<>();

    record Binding(String owner, String manifestSha256, String inputSha256) {}
    private final Map<Binding,CtdbWorker.Reference> trusted;
    private CtdbWorker.Reference reference(Properties p) {
        return trusted.get(new Binding(p.getProperty("owner"),p.getProperty("manifestSha256"),p.getProperty("sha256")));
    }
    Store(Path root, LongSupplier clock) throws IOException { this(root,clock,Map.of()); }
    Store(Path root, LongSupplier clock, Map<Binding,CtdbWorker.Reference> trusted) throws IOException {
        this.trusted = Map.copyOf(trusted);
        this.root = Files.createDirectories(root);
        this.clock = clock;
    }
    public void close() { worker.close(); }
    private Path audio(String id) { return root.resolve(id + ".pcm"); }
    private Path meta(String id) { return root.resolve(id + ".state"); }
    private static Server.Problem conflict() { return new Server.Problem(409,"CONFLICT"); }
    private static Server.Problem missing() { return new Server.Problem(404,"NOT_FOUND"); }

    private Properties load(String id) throws IOException {
        var p = new Properties();
        try (var in = Files.newInputStream(meta(id))) { p.load(in); }
        return p;
    }
    private void save(String id, Properties p) throws IOException {
        Path tmp = root.resolve(id + ".tmp");
        try {
            try (var out = new FileOutputStream(tmp.toFile())) {
                p.store(out,null);
                out.getFD().sync();
            }
            Files.move(tmp,meta(id),ATOMIC_MOVE,REPLACE_EXISTING);
        } finally { Files.deleteIfExists(tmp); }
    }
    private static long number(Properties p, String key) { return Long.parseLong(p.getProperty(key)); }
    private boolean expired(Properties p) { return clock.getAsLong() >= number(p,"expires"); }
    private Properties owner(String owner, String id) throws IOException {
        if (!Files.exists(meta(id))) throw missing();
        Properties p = load(id);
        if (!owner.equals(p.getProperty("owner")) || expired(p)) throw missing();
        return p;
    }
    private String describe(String id, Properties p) {
        return "{\"version\":1,\"id\":\"" + id + "\",\"status\":\"" + p.getProperty("status") +
            "\",\"offset\":" + number(p,"offset") + ",\"expiresAt\":" + number(p,"expires") + "}";
    }

    synchronized String create(String owner, Request req) throws IOException {
        req.schema("version jobId purpose consent size sha256 manifestSha256");
        if (!req.yes("consent")) throw new Server.Problem(403,"CONSENT_REQUIRED");
        Request.require(req.string("purpose").equals("CTDB_REPAIR"));
        req.hash("manifestSha256");
        long size = req.number("size");
        Request.require(size > 0 && size <= 1073741824 && size%4 == 0);
        String id = Server.hash(owner + ":" + req.string("jobId"));
        String fingerprint = Server.hash(req.canonical());
        if (Files.exists(meta(id))) {
            Properties existing = owner(owner,id);
            if (!fingerprint.equals(existing.getProperty("fingerprint"))) throw conflict();
            return describe(id,existing);
        }
        long reserved = trusted.isEmpty() ? size : 2*size;
        int count = 0;
        try (var files = Files.newDirectoryStream(root,"*.state")) {
            for (Path file : files) {
                var p = load(file.getFileName().toString().substring(0,64));
                if (++count > 255) throw new Server.Problem(429,"SESSION_LIMIT");
                if (Set.of("UPLOADING","QUEUED").contains(p.getProperty("status")))
                    reserved += (trusted.isEmpty() ? 1 : 2)*number(p,"size");
                if ("REPAIRED".equals(p.getProperty("status"))) reserved += number(p,"size");
            }
        }
        if (reserved > 2L*1024*1024*1024 || Files.getFileStore(root).getUsableSpace() < size)
            throw new Server.Problem(507,"STORAGE_LIMIT");
        var p = new Properties();
        p.setProperty("owner",owner);
        p.setProperty("fingerprint",fingerprint);
        p.setProperty("sha256",req.hash("sha256"));
        p.setProperty("manifestSha256",req.hash("manifestSha256"));
        p.setProperty("size",Long.toString(size));
        p.setProperty("offset","0");
        p.setProperty("expires",Long.toString(clock.getAsLong()+DAY));
        p.setProperty("status","UPLOADING");
        save(id,p);
        return describe(id,p);
    }

    synchronized String inspect(String owner, String id, boolean delete) throws IOException {
        var p = owner(owner,id);
        if (delete) {
            p.setProperty("status","CANCELLED");
            save(id,p);
            purge(id);
        }
        return describe(id,p);
    }
    private void purge(String id) throws IOException {
        Process process = running.get(id);
        if (process != null) process.destroyForcibly().onExit().join();
        Files.deleteIfExists(audio(id));
        Files.deleteIfExists(CtdbWorker.staging(result(id)));
        Files.deleteIfExists(result(id));
    }
    private Path result(String id) { return root.resolve(id+".result"); }
    record Download(InputStream stream, long size, String sha) {}
    synchronized Download download(String owner, String id) throws IOException {
        Properties p = owner(owner,id);
        var ref = reference(p);
        if (ref==null || !"REPAIRED".equals(p.getProperty("status")) || !Files.isRegularFile(result(id))
            || !CtdbWorker.verified(result(id),ref.size(),ref.resultSha()) || expired(p)) throw missing();
        return new Download(Files.newInputStream(result(id),LinkOption.NOFOLLOW_LINKS),ref.size(),ref.resultSha());
    }

    synchronized String append(String owner, String id, long offset, String hash, byte[] chunk) throws IOException {
        var p = owner(owner,id);
        long size = number(p,"size");
        if (!"UPLOADING".equals(p.getProperty("status")) || offset != number(p,"offset") ||
            chunk.length == 0 || chunk.length > size-offset) throw conflict();
        if (!HexFormat.of().formatHex(Server.digest().digest(chunk)).equals(hash))
            throw new Server.Problem(422,"DIGEST_MISMATCH");
        // Metadata commits last. A torn append past the checkpoint is overwritten on retry.
        try (var file = new RandomAccessFile(audio(id).toFile(),"rw")) {
            if (file.length() < offset) throw conflict();
            file.setLength(offset);
            file.seek(offset);
            file.write(chunk);
            file.getFD().sync();
        }
        offset += chunk.length;
        p.setProperty("offset",Long.toString(offset));
        if (offset == size) p.setProperty("status","QUEUED");
        save(id,p);
        if (offset == size) enqueue(id);
        return describe(id,p);
    }

    private void enqueue(String id) {
        if (scheduled.add(id)) worker.execute(() -> {
            try { verify(id); }
            catch (IOException | InterruptedException e) { System.err.println("Worker interrupted; cleanup or retry scheduled"); }
            finally {
                synchronized (this) {
                    Process process = running.remove(id);
                    if (process != null && process.isAlive()) process.destroyForcibly();
                    scheduled.remove(id);
                }
            }
        });
    }
    private void verify(String id) throws IOException, InterruptedException {
        Process process;
        CtdbWorker.Reference ref;
        synchronized (this) {
            if (!Files.exists(meta(id))) return;
            var p = load(id);
            if (expired(p) || !"QUEUED".equals(p.getProperty("status"))) return;
            ref = reference(p);
            if (ref!=null && ref.size()!=number(p,"size")) ref = null;
            Files.deleteIfExists(CtdbWorker.staging(result(id)));
            Files.deleteIfExists(result(id));
            var builder = new ProcessBuilder(Path.of(System.getProperty("java.home"),"bin","java").toString(),
                "-Xmx32m","-cp",System.getProperty("java.class.path"));
            if (ref==null) {
                builder.command().addAll(List.of("DigestWorker",p.getProperty("sha256"),p.getProperty("size")));
                builder.redirectInput(audio(id).toFile());
            } else builder.command().add("CtdbWorker");
            builder.environment().keySet().removeIf(k -> !k.equalsIgnoreCase("SystemRoot"));
            builder.redirectOutput(ProcessBuilder.Redirect.DISCARD).redirectError(ProcessBuilder.Redirect.DISCARD);
            process = builder.start();
            running.put(id,process);
            if (ref!=null) new CtdbWorker.Job(audio(id),result(id),p.getProperty("sha256"),ref).send(process);
        }
        if (!process.waitFor(120,TimeUnit.SECONDS)) process.destroyForcibly().waitFor();
        boolean verified = ref!=null && process.exitValue()==0 && Files.isRegularFile(result(id))
            && CtdbWorker.verified(result(id),ref.size(),ref.resultSha());
        synchronized (this) {
            if (!Files.exists(meta(id))) return;
            var p = load(id);
            if (!"QUEUED".equals(p.getProperty("status"))) return;
            if (expired(p)) { purge(id); Files.delete(meta(id)); return; }
            String status = switch (process.exitValue()) {
                case 0 -> ref==null ? "NOT_AUTHORIZED" : verified ? "REPAIRED" : "WORKER_FAILED";
                case CtdbWorker.DIGEST -> "DIGEST_MISMATCH";
                case CtdbWorker.REJECT -> "REJECTED";
                case CtdbWorker.UNCHANGED -> "UNCHANGED";
                default -> "WORKER_FAILED";
            };
            p.setProperty("status",status);
            save(id,p);
            if (status.equals("REPAIRED")) Files.deleteIfExists(audio(id));
            else purge(id);
        }
    }

    synchronized void sweep() throws IOException {
        try (var files = Files.newDirectoryStream(root,"*.state")) {
            for (Path file : files) {
                String id = file.getFileName().toString().substring(0,64);
                try {
                    var p = load(id);
                    if (expired(p)) {
                        purge(id);
                        Files.delete(file);
                    } else switch (p.getProperty("status")) {
                        case "QUEUED" -> enqueue(id);
                        case "UPLOADING" -> { }
                        case "REPAIRED" -> Files.deleteIfExists(audio(id));
                        default -> purge(id);
                    }
                } catch (IOException | RuntimeException e) { System.err.println("Session maintenance failed; retry scheduled"); }
            }
        }
    }

    synchronized String submit(String owner, Request req) throws IOException {
        req.schema("version database discId toc key consent source quality complete offset payloadSha256");
        if (!req.yes("consent")) throw new Server.Problem(403,"CONSENT_REQUIRED");
        var disc = req.disc();
        req.hash("payloadSha256");
        if (!req.string("source").equals("ORIGINAL") || !req.string("quality").equals("SECURE") ||
            !req.yes("complete") || req.number("offset") < -100000 || req.number("offset") > 100000)
            throw new Server.Problem(403,"INELIGIBLE");
        String id = Server.hash(owner + ":" + disc.database() + ":" + req.string("key"));
        String fingerprint = Server.hash(req.canonical());
        if (Files.exists(meta(id))) {
            if (!fingerprint.equals(load(id).getProperty("fingerprint"))) throw conflict();
        } else {
            try (var files = Files.list(root)) {
                if (files.filter(f -> f.toString().endsWith(".state")).limit(256).count() >= 256)
                    throw new Server.Problem(429,"SESSION_LIMIT");
            }
            var p = new Properties();
            p.setProperty("fingerprint",fingerprint);
            p.setProperty("status","NOT_AUTHORIZED");
            p.setProperty("expires",Long.toString(clock.getAsLong()+DAY));
            save(id,p);
        }
        return "{\"version\":1,\"status\":\"NOT_AUTHORIZED\",\"requestId\":\"" + id + "\"}";
    }
}
