// SPDX-License-Identifier: Apache-2.0
import java.io.*;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.*;
import java.util.*;
import java.util.zip.CRC32;
import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

/** Offline CUETools 2.2.6, offset zero, contiguous INDEX 01 stereo PCM only.
 * A trusted local caller binds the raw matrix, protected CTDB CRC and complete
 * corrected PCM SHA-256 (including excluded edges) to a single recording.
 * File names and pins arrive on a private pipe, never the command line.
 * The caller owns a private directory and must reap .part on forced termination.
 */
public final class CtdbWorker {
    static final int DIGEST = 42, REJECT = 43, UNCHANGED = 44;
    private static final int LANES = 11760, ROW = 2*LANES, ROOTS = 8, ORDER = 65535;
    private static final int[] log = new int[ORDER+1], exp = new int[ORDER+ROOTS];
    static {
        int x = 1;
        for (int i=0; i<exp.length; i++) {
            exp[i] = x;
            if (i<ORDER) log[x] = i;
            x = (x<<1) ^ (x<32768 ? 0 : 0x1100b);
        }
    }
    record Reference(Path raw, long size, long crc, String rawSha, String resultSha) {}
    record Job(Path input, Path output, String inputSha, Reference reference) {
        void send(Process child) throws IOException {
            try (var pipe = new DataOutputStream(child.getOutputStream())) {
                pipe.writeUTF(input.toString()); pipe.writeUTF(reference.raw.toString()); pipe.writeUTF(output.toString());
                pipe.writeLong(reference.size); pipe.writeLong(reference.crc);
                pipe.writeUTF(inputSha); pipe.writeUTF(reference.rawSha); pipe.writeUTF(reference.resultSha);
            }
        }
    }
    public static void main(String[] args) {
        int status = REJECT;
        try (var pipe = new DataInputStream(System.in)) {
            Path input = Path.of(pipe.readUTF()), raw = Path.of(pipe.readUTF()), output = Path.of(pipe.readUTF());
            long size = pipe.readLong(), crc = pipe.readLong();
            String inputSha = pipe.readUTF();
            var ref = new Reference(raw,size,crc,pipe.readUTF(),pipe.readUTF());
            if (pipe.read()==-1) status = repair(new Job(input,output,inputSha,ref));
        } catch (IOException | RuntimeException ignored) { status = REJECT; }
        System.exit(status);
    }
    private static MessageDigest digest() {
        try { return MessageDigest.getInstance("SHA-256"); }
        catch (NoSuchAlgorithmException e) { throw new AssertionError(e); }
    }
    private static boolean matches(MessageDigest digest, String expected) {
        return HexFormat.of().formatHex(digest.digest()).equals(expected);
    }
    private static DataInputStream open(Path file) throws IOException {
        if (!Files.isRegularFile(file,NOFOLLOW_LINKS)) throw new IOException();
        return new DataInputStream(Files.newInputStream(file,NOFOLLOW_LINKS));
    }
    private static int word(byte[] b, int p) { return (b[p]&255) | ((b[p+1]&255)<<8); }
    private static void accumulate(int[] moments, byte[] row) {
        for (int k=0; k<ROOTS; k++) {
            int base = k*LANES;
            for (int lane=0; lane<LANES; lane++) {
                int v = moments[base+lane];
                moments[base+lane] = (v==0 ? 0 : exp[log[v]+k]) ^ word(row,2*lane);
            }
        }
    }
    // One altered symbol contributes E * (2^distance)^k. Require all eight witnesses.
    private static int locate(int[] moments, byte[] raw, int rows, int[] positions, int[] masks) {
        int count = 0;
        for (int lane=0; lane<LANES; lane++) {
            int e = moments[lane] ^ word(raw,2*lane);
            int first = moments[LANES+lane] ^ word(raw,ROW+2*lane);
            if ((e==0)!=(first==0)) return -1;
            int distance = (log[first]-log[e]+ORDER)%ORDER;
            if (distance>=rows) return -1;
            for (int k=2; k<ROOTS; k++) {
                int i = k*LANES+lane;
                int predicted = e==0 ? 0 : exp[(log[e]+distance*k)%ORDER];
                if ((moments[i]^word(raw,2*i))!=predicted) return -1;
            }
            if (e!=0) {
                positions[lane] = rows-distance;
                masks[lane] = e;
                count++;
            }
        }
        return count;
    }
    private static int repair(Job job) throws IOException {
        Reference ref = job.reference;
        if (ref.size<3L*ROW || ref.size>1073741824L || ref.size%2352!=0 || ref.crc<0 || ref.crc>0xffffffffL
            || Files.exists(job.output,NOFOLLOW_LINKS)) return REJECT;
        int rows = (int)(ref.size/ROW)-2;
        byte[] raw;
        try (var in = open(ref.raw)) { raw = in.readNBytes(ROOTS*ROW+1); }
        if (raw.length!=ROOTS*ROW || !HexFormat.of().formatHex(digest().digest(raw)).equals(ref.rawSha)) return REJECT;
        int[] moments = new int[ROOTS*LANES];
        byte[] buffer = new byte[ROW];
        MessageDigest source = digest();
        try (var in = open(job.input)) {
            for (int pos=0; pos<ref.size; pos+=ROW) {
                int n = (int)Math.min(ROW,ref.size-pos);
                if (in.readNBytes(buffer,0,n)!=n) return DIGEST;
                source.update(buffer,0,n);
                if (pos>=ROW && pos<=rows*ROW) accumulate(moments,buffer);
            }
            if (in.read()!=-1 || !matches(source,job.inputSha)) return DIGEST;
        }
        int[] positions = new int[LANES], masks = new int[LANES];
        int count = locate(moments,raw,rows,positions,masks);
        if (count<0) return REJECT;
        Path part = staging(job.output);
        if (Files.getFileStore(part.toAbsolutePath().getParent()).supportsFileAttributeView("posix"))
            Files.createFile(part,PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
        else Files.createFile(part); // inherits private directory ACL on Windows
        try {
            CRC32 crc = new CRC32();
            MessageDigest corrected = digest();
            try (var in = open(job.input); var out = Files.newOutputStream(part,StandardOpenOption.WRITE,NOFOLLOW_LINKS)) {
                for (int pos=0; pos<ref.size; pos+=ROW) {
                    int n = (int)Math.min(ROW,ref.size-pos);
                    in.readFully(buffer,0,n);
                    source.update(buffer,0,n);
                    if (pos>=ROW && pos<=rows*ROW) {
                        for (int i=0; i<LANES; i++) if (positions[i]==pos/ROW) {
                            buffer[2*i] ^= (byte)masks[i];
                            buffer[2*i+1] ^= (byte)(masks[i]>>>8);
                        }
                        crc.update(buffer);
                    }
                    corrected.update(buffer,0,n);
                    out.write(buffer,0,n);
                }
                if (in.read()!=-1 || !matches(source,job.inputSha)) return DIGEST;
            }
            if (crc.getValue()!=ref.crc || !matches(corrected,ref.resultSha) || !verified(part,ref.size,ref.resultSha)) return REJECT;
            if (count==0) return UNCHANGED;
            Files.move(part,job.output);
            return 0;
        } finally { Files.deleteIfExists(part); }
    }
    static Path staging(Path output) { return output.resolveSibling(output.getFileName()+".part"); }
    static boolean verified(Path file, long size, String sha) throws IOException {
        MessageDigest hash = digest();
        try (var in = open(file)) {
            byte[] buffer = new byte[ROW];
            while (size>0) {
                int n = (int)Math.min(size,ROW);
                in.readFully(buffer,0,n);
                hash.update(buffer,0,n);
                size -= n;
            }
            return in.read()==-1 && matches(hash,sha);
        }
    }
}
