// SPDX-License-Identifier: Apache-2.0
import com.sun.net.httpserver.*;
import java.io.*;
import java.net.*;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.LongSupplier;
import java.util.regex.Pattern;
import static java.nio.charset.StandardCharsets.UTF_8;

public final class Server implements AutoCloseable {
    record Disc(long version, String database, String discId, List<Integer> toc) {
        Disc { toc = List.copyOf(toc); }
    }
    record Reply(Disc disc, List<Reference> records) {}
    record Reference(int track, String checksum, int version, int confidence, int offset) {
        String json() {
            if (track != 0 || version != 1 || !checksum.matches("[0-9a-fA-F]{8}") ||
                confidence < 0 || Math.abs((long)offset) > 100000) throw new Problem(502,"BAD_REFERENCE");
            return "{\"track\":" + track + ",\"checksum\":\"" + checksum + "\",\"version\":" + version +
                ",\"confidence\":" + confidence + ",\"offset\":" + offset + "}";
        }
    }
    interface Lookup { Reply find(Disc disc) throws IOException, InterruptedException; }
    static final class Problem extends RuntimeException {
        final int code;
        Problem(int code, String message) { super(message); this.code = code; }
    }

    private final HttpServer http;
    private final ExecutorService requests = new ThreadPoolExecutor(4,4,0,TimeUnit.SECONDS,
        new ArrayBlockingQueue<>(32), new ThreadPoolExecutor.AbortPolicy());
    private final ScheduledExecutorService maintenance = Executors.newSingleThreadScheduledExecutor();
    private final Set<String> owners = new HashSet<>();
    private final Map<String,Integer> usage = new HashMap<>();
    private final LongSupplier clock;
    private final LookupProxy lookup;
    private final CtdbSnapshot.Source snapshots;
    private final int limit;
    private final Store store;
    private long window;

    Server(Path root, int port, Set<String> tokens, LongSupplier clock, Lookup lookup, int limit) throws IOException {
        this(root,port,tokens,clock,lookup,limit,null);
    }
    // Only isolated tests supply a trust map (empty for digest/receipt experiments).
    Server(Path root, int port, Set<String> tokens, LongSupplier clock, Lookup lookup, int limit,
           Map<Store.Binding,CtdbWorker.Reference> trusted) throws IOException {
        this(root,port,tokens,clock,lookup,limit,trusted,null);
    }
    Server(Path root, int port, Set<String> tokens, LongSupplier clock, Lookup lookup, int limit,
           Map<Store.Binding,CtdbWorker.Reference> trusted, CtdbSnapshot.Source snapshots) throws IOException {
        Request.require(trusted == null || snapshots == null); // A snapshot never enables writable experiments.
        Request.require(!tokens.isEmpty());
        for (String token : tokens) {
            Request.require(token.matches("[A-Za-z0-9._~-]{32,128}"));
            owners.add(hash(token));
        }
        this.lookup = new LookupProxy(lookup,clock);
        this.snapshots = snapshots;
        this.clock = clock;
        this.limit = limit;
        store = trusted == null ? null : new Store(root,clock,trusted);
        http = HttpServer.create(new InetSocketAddress("127.0.0.1",port),32);
        http.createContext("/",this::handle);
        http.setExecutor(requests);
        if (store != null) maintenance.scheduleWithFixedDelay(this::cleanup,0,30,TimeUnit.SECONDS);
        else warnLegacyState(root);
        http.start();
    }

    // Names are hints, not proof of ownership. Store.sweep() would also resume queued jobs.
    private static void warnLegacyState(Path root) {
        try {
            var attrs = Files.readAttributes(root,BasicFileAttributes.class,LinkOption.NOFOLLOW_LINKS);
            if (attrs.isDirectory() && !attrs.isOther()) {
                var legacy = Pattern.compile("[0-9a-f]{64}\\.(state|pcm|tmp|result(?:\\.part)?)");
                try (var entries = Files.newDirectoryStream(root, p -> legacy.matcher(p.getFileName().toString()).matches())) {
                    if (!entries.iterator().hasNext()) return;
                }
            }
        } catch (NoSuchFileException absent) {
            return;
        } catch (IOException | DirectoryIteratorException | SecurityException unavailable) {
            // An inaccessible state directory must not prevent read-only queries.
        }
        System.err.println("WARNING: Possible legacy uploads or inaccessible state directory. " +
            "Automatic 24-hour cleanup is disabled; manual review of the old state directory " +
            "(default: server/build/state) is required. Verify ownership and expiry before removal.");
    }

    int port() { return http.getAddress().getPort(); }
    void cleanup() {
        if (store == null) return;
        try { store.sweep(); }
        catch (IOException | RuntimeException e) { System.err.println("Storage maintenance failed; retry scheduled"); }
    }
    public void close() {
        http.stop(0);
        requests.close();
        maintenance.close();
        if (store != null) store.close();
    }

    static MessageDigest digest() {
        try { return MessageDigest.getInstance("SHA-256"); }
        catch (NoSuchAlgorithmException e) { throw new AssertionError(e); }
    }
    static String hash(String value) { return HexFormat.of().formatHex(digest().digest(value.getBytes(UTF_8))); }

    private synchronized String authenticate(Headers headers) {
        long minute = clock.getAsLong()/60000;
        if (window != minute) { window = minute; usage.clear(); }
        var auth = headers.get("Authorization");
        String owner = auth != null && auth.size()==1 && auth.getFirst().startsWith("Bearer ")
            ? hash(auth.getFirst().substring(7)) : "";
        boolean known = owners.contains(owner);
        if (usage.merge(known ? owner : "",1,Integer::sum) > limit) throw new Problem(429,"LIMIT");
        if (!known) throw new Problem(401,"UNAUTHORIZED");
        return owner;
    }

    private void handle(HttpExchange exchange) throws IOException {
        try (exchange) {
            int code = 200;
            String body;
            try { body = dispatch(exchange); }
            catch (Problem p) { code = p.code; body = p.getMessage(); }
            catch (IllegalArgumentException e) { code = 400; body = "INVALID"; }
            catch (IOException e) { code = 503; body = "UNAVAILABLE"; }
            catch (RuntimeException e) { code = 500; body = "INTERNAL_ERROR"; }
            if (body==null || exchange.getResponseCode()!=-1) return;
            if (code != 200) body = status(exchange.getRequestURI().toString().startsWith("/v2/") ? 2 : 1,body);
            byte[] bytes = body.getBytes(UTF_8);
            var headers = exchange.getResponseHeaders();
            if (code != 200 || !headers.containsKey("Content-Type")) headers.set("Content-Type","application/json");
            headers.set("Cache-Control","no-store");
            if (code == 401) headers.set("WWW-Authenticate","Bearer");
            exchange.sendResponseHeaders(code,bytes.length);
            exchange.getResponseBody().write(bytes);
        }
    }

    static String status(String name) { return status(1,name); }
    static String status(int version, String name) { return "{\"version\":" + version + ",\"status\":\"" + name + "\"}"; }
    private static byte[] read(HttpExchange exchange, int max) throws IOException {
        byte[] bytes = exchange.getRequestBody().readNBytes(max+1);
        if (bytes.length > max) throw new Problem(413,"TOO_LARGE");
        return bytes;
    }
    private static String header(Headers headers, String name) {
        var values = headers.get(name);
        Request.require(values != null && values.size()==1);
        return values.getFirst();
    }

    private String dispatch(HttpExchange exchange) throws IOException {
        var headers = exchange.getRequestHeaders();
        String owner = authenticate(headers);
        String path = exchange.getRequestURI().toString();
        String method = exchange.getRequestMethod();
        if (path.startsWith("/v2/")) {
            if (!"/v2/ctdb".equals(exchange.getRequestURI().getRawPath())) throw new Problem(404,"NOT_FOUND");
            if (!method.equals("GET")) throw new Problem(405,"METHOD");
            if (snapshots == null) throw new Problem(403,"NOT_AUTHORIZED");
            if (headers.containsKey("Transfer-Encoding") || headers.containsKey("Content-Length") &&
                !header(headers,"Content-Length").equals("0")) throw new Problem(413,"TOO_LARGE");
            var query = exchange.getRequestURI().getRawQuery();
            Request.require(query != null && query.startsWith("toc=") && exchange.getRequestURI().getRawFragment()==null);
            if (query.length() > 4+1+99*7) throw new Problem(413,"TOO_LARGE");
            var snapshot = lookup.snapshot(snapshots,query.substring(4));
            var response = exchange.getResponseHeaders();
            response.set("Content-Type","application/xml; charset=utf-8");
            response.set("X-Open2352-Protocol","2");
            response.set("X-Open2352-Snapshot",snapshot.version());
            response.set("X-Open2352-Complete",Boolean.toString(snapshot.complete()));
            return snapshot.xml();
        }
        if (path.equals("/v1/capabilities") && method.equals("GET"))
            return "{\"version\":1,\"production\":false,\"repair\":false,\"submission\":false,\"maxChunkBytes\":1048576,\"retentionHours\":24,\"lookup\":" +
                lookup.capabilities() + "}";
        if (store == null && !path.equals("/v1/lookup")) throw new Problem(404,"NOT_FOUND");
        if (method.equals("GET") && path.matches("/v1/uploads/[0-9a-f]{64}/result")) {
            var download = store.download(owner,path.split("/")[3]);
            try (var stream = download.stream()) {
                var response = exchange.getResponseHeaders();
                response.set("Content-Type","application/octet-stream");
                response.set("Cache-Control","no-store");
                response.set("X-Result-SHA256",download.sha());
                exchange.sendResponseHeaders(200,download.size());
                stream.transferTo(exchange.getResponseBody());
            }
            return null;
        }
        if (path.matches("/v1/uploads/[0-9a-f]{64}")) {
            String id = path.substring(path.lastIndexOf('/')+1);
            return switch (method) {
                case "GET", "DELETE" -> store.inspect(owner,id,method.equals("DELETE"));
                case "PUT" -> store.append(owner,id,Long.parseLong(header(headers,"Upload-Offset")),
                    header(headers,"X-Chunk-SHA256"),read(exchange,1048576));
                default -> throw new Problem(405,"METHOD");
            };
        }
        if (!method.equals("POST")) throw new Problem(405,"METHOD");
        var req = new Request(new String(read(exchange,16384),UTF_8));
        return switch (path) {
            case "/v1/lookup" -> lookup(req);
            case "/v1/uploads" -> store.create(owner,req);
            case "/v1/submissions" -> store.submit(owner,req);
            default -> throw new Problem(404,"NOT_FOUND");
        };
    }

    private String lookup(Request req) {
        req.schema("version database discId toc");
        return lookup.lookup(req.disc());
    }

    public static void main(String[] args) throws IOException {
        String tokens = System.getenv("OPEN2352_TOKENS");
        if (tokens == null) throw new IllegalArgumentException("Set OPEN2352_TOKENS (comma-separated random 32-128 character tokens)");
        var server = new Server(Path.of("server/build/state"),8080,Set.of(tokens.split(",")),System::currentTimeMillis,null,120);
        Runtime.getRuntime().addShutdownHook(new Thread(server::close));
        System.out.println("Listening on http://127.0.0.1:8080/v1/ (no upstream)");
    }
}
