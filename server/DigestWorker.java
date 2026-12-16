// SPDX-License-Identifier: Apache-2.0
import java.io.*;
import java.security.*;
import java.util.HexFormat;

// Receives a read-only stream, never an API credential, filename or upstream address.
public final class DigestWorker {
    public static void main(String[] args) throws Exception {
        var digest = MessageDigest.getInstance("SHA-256");
        try (var stream = new DigestInputStream(System.in,digest)) {
            long length = stream.transferTo(OutputStream.nullOutputStream());
            if (length != Long.parseLong(args[1]) || !HexFormat.of().formatHex(digest.digest()).equals(args[0]))
                System.exit(42);
        }
    }
}
