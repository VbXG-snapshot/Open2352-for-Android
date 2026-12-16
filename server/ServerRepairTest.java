// SPDX-License-Identifier: Apache-2.0
import java.io.*;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.zip.CRC32;

// CUETools 2.2.6 numerical measurements from CtdbRecoveryTest, not worker-generated expectations.
public final class ServerRepairTest {
    static final int ROW = 23520, SIZE = 601 * 2352;
    static final long CRC = 0xf6ff7da5L;
    static final byte[] original = new byte[SIZE], raw = new byte[8 * ROW];
    static Path root;
    static void check(boolean ok, String message) { if (!ok) throw new AssertionError(message); }
    static String sha(byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }
    static void word(byte[] data, int row, int lane, int value) {
        int i = row * ROW + 2 * lane;
        data[i] = (byte)value;
        data[i+1] = (byte)(value >>> 8);
    }
    static void lane(int lane, String hex) {
        int k = 0;
        for (String value : hex.split(" ")) word(raw,k++,lane,Integer.parseInt(value,16));
    }
    static byte[] damage(byte[] source) {
        byte[] bytes = source.clone();
        bytes[ROW] = bytes[ROW+1] = -1;
        bytes[ROW+2] = 41;
        bytes[59*ROW-1] = 0;
        return bytes;
    }
    static long crc(byte[] bytes) {
        CRC32 crc = new CRC32();
        crc.update(bytes,ROW,58*ROW);
        return crc.getValue();
    }
    static void run(byte[] input, byte[] record, long target, byte[] expected, int code) throws Exception {
        Path pcm = Files.write(root.resolve("input"),input), reference = Files.write(root.resolve("raw"),record);
        Path result = root.resolve("result");
        var builder = new ProcessBuilder(Path.of(System.getProperty("java.home"),"bin","java").toString(),
            "-Xmx32m","-cp",System.getProperty("java.class.path"),"CtdbWorker");
        builder.environment().keySet().removeIf(k -> !k.equalsIgnoreCase("SystemRoot"));
        Process child = builder.start();
        try {
            try (var out = new DataOutputStream(child.getOutputStream())) {
                out.writeUTF(pcm.toString()); out.writeUTF(reference.toString()); out.writeUTF(result.toString());
                out.writeLong(SIZE); out.writeLong(target);
                out.writeUTF(sha(input)); out.writeUTF(sha(record)); out.writeUTF(sha(expected));
            }
            check(child.waitFor(15,TimeUnit.SECONDS),"timeout");
            check(child.exitValue()==code,"expected " + code + " got " + child.exitValue());
            check(child.getInputStream().read()==-1 && child.getErrorStream().read()==-1,"worker leaked diagnostics");
        } finally { child.destroyForcibly().waitFor(); }
        if (code==0) {
            check(Arrays.equals(expected,Files.readAllBytes(result)),"wrong output");
            Files.delete(result);
        }
        check(Arrays.equals(input,Files.readAllBytes(pcm)) && Arrays.equals(record,Files.readAllBytes(reference)),"mutation");
        try (var files = Files.list(root)) { check(files.count()==2,"leftover result or staging"); }
    }
    static void vectors() throws Exception {
        word(original,1,0,0x1234); word(original,4,0,0x4567); word(original,42,1,0x8001);
        word(original,58,11759,0xabcd); word(original,29,5555,0x0123);
        lane(0,"5753 11EB 1365 7491 A989 00AE 2E8C BEFB");
        lane(1,"8001 1DF4 B5E1 6227 AFB6 0154 09C0 0157");
        lane(5555,"0123 E9A2 5C18 3799 ED83 5BE2 759A 6C58");
        lane(11759,"ABCD ABCD ABCD ABCD ABCD ABCD ABCD ABCD");
        byte[] bad = damage(original);
        check(sha(raw).equals("ec879daf0ae3f71e55499aa34135ef6a3a919ea455f4e4714cb131190faa2090") && crc(bad)==0x49bfc377L,"sparse oracle");
        run(bad,raw,CRC,original,0);
        byte[] dense = new byte[SIZE], matrix = new byte[8*ROW];
        for (int i=0; i<SIZE; i++) dense[i]=(byte)(i%251);
        // Direct bit recurrence independent of production field tables.
        for (int lane=0; lane<11760; lane++) for (int k=0; k<8; k++) {
            int v=0;
            for (int row=1; row<=58; row++) {
                for (int n=0; n<k; n++) v=(v<<1)^((v&32768)==0 ? 0 : 0x1100b);
                int p=row*ROW+lane*2;
                v ^= (dense[p]&255) | ((dense[p+1]&255)<<8);
            }
            word(matrix,k,lane,v);
        }
        check(sha(matrix).equals("211f113fa7306bed47b7cc402016079dbfcf53cd0948fa2666c38ad621aef977") && crc(damage(dense))==0xea685515L,"dense oracle");
        run(damage(dense),matrix,0xe4271471L,dense,0);
        byte[] burst = new byte[SIZE];
        Arrays.fill(burst,300*2352,310*2352,(byte)-1);
        check(crc(burst)==0xba081c68L,"burst oracle");
        run(burst,new byte[raw.length],0x4d7a5233L,new byte[SIZE],0);
        run(bad,raw,CRC^1,original,43);
        run(bad,raw,CRC,bad,43);
        run(bad,new byte[32],CRC,original,43);
        run(Arrays.copyOf(bad,SIZE-1),raw,CRC,original,42);
        byte[] corrupt = raw.clone(); corrupt[corrupt.length-1]=1;
        run(bad,corrupt,CRC,original,43);
        byte[] twice = bad.clone(); word(twice,2,0,0xffff);
        run(twice,raw,CRC,original,43);
        run(original,raw,CRC,original,44);
        bad[0]=1;
        run(bad,raw,CRC,original,43);
    }
    static void delivery() throws Exception {
        byte[] bad = damage(original);
        Path record = Files.write(root.resolve("raw"),raw);
        var key = new Store.Binding(Server.hash(ServerTest.A),"a".repeat(64),sha(bad));
        var trusted = Map.of(key,new CtdbWorker.Reference(record,SIZE,CRC,sha(raw),sha(original)));
        String manifest = ServerTest.manifest("local",sha(bad)).replace("\"size\":8,","\"size\":"+SIZE+",");
        try (var server = new Server(root,0,Set.of(ServerTest.A,ServerTest.B),ServerTest.now::get,null,1000,trusted)) {
            ServerTest.base = "http://127.0.0.1:"+server.port()+"/v1/";
            String route = ServerTest.session(manifest), download = route+"/result";
            ServerTest.call("GET",download,ServerTest.A,"",404,"NOT_FOUND");
            for (int start=0; start<SIZE; start+=1000000) {
                byte[] chunk = Arrays.copyOfRange(bad,start,Math.min(SIZE,start+1000000));
                var request = java.net.http.HttpRequest.newBuilder(java.net.URI.create(ServerTest.base+route))
                    .header("Authorization","Bearer "+ServerTest.A).header("Upload-Offset",""+start)
                    .header("X-Chunk-SHA256",sha(chunk)).PUT(java.net.http.HttpRequest.BodyPublishers.ofByteArray(chunk)).build();
                check(ServerTest.client.send(request,java.net.http.HttpResponse.BodyHandlers.discarding()).statusCode()==200,"upload");
            }
            ServerTest.await(route,"REPAIRED");
            server.cleanup();
            ServerTest.call("GET",download,ServerTest.B,"",404,"NOT_FOUND");
            ServerTest.call("GET",download,"unknown","",401,"UNAUTHORIZED");
            var get = java.net.http.HttpRequest.newBuilder(java.net.URI.create(ServerTest.base+download))
                .header("Authorization","Bearer "+ServerTest.A).build();
            var result = ServerTest.client.send(get,java.net.http.HttpResponse.BodyHandlers.ofByteArray());
            check(result.statusCode()==200 && Arrays.equals(result.body(),original),"private result");
            String id = route.substring(8);
            check(!Files.exists(root.resolve(id+".pcm")),"retained source");
            Files.write(root.resolve(id+".result"),bad);
            ServerTest.call("GET",download,ServerTest.A,"",404,"NOT_FOUND");
            ServerTest.call("DELETE",route,ServerTest.A,"",200,"CANCELLED");
            ServerTest.call("GET",download,ServerTest.A,"",404,"NOT_FOUND");
            check(!Files.exists(root.resolve(id+".result")),"retained result");
        } finally { ServerTest.client.close(); }
    }
    public static void main(String[] args) throws Exception {
        root = Files.createTempDirectory(Path.of("server/build"),"repair-");
        try {
            vectors();
            delivery();
            System.out.println("PASS isolated sparse, dense, full-stride repair, integrity, rejection and cleanup");
        } finally {
            try (var files = Files.walk(root)) {
                for (Path path : files.sorted(Comparator.reverseOrder()).toList()) Files.delete(path);
            }
        }
    }
}
