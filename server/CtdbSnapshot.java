// SPDX-License-Identifier: Apache-2.0
import java.io.IOException;
import java.util.*;

// Candidate v2 fixture boundary, not a storage schema. One call returns one consistent
// TOCID bucket and its publication metadata. Complete means full AND unfiltered.
record CtdbSnapshot(String version, boolean complete, String tocId, List<Entry> entries) {
    interface Source { CtdbSnapshot find(String tocId) throws IOException, InterruptedException; }

    private static void valid(boolean ok) { if (!ok) throw new Server.Problem(502,"BAD_REFERENCE"); }
    private static void limit(boolean ok) { if (!ok) throw new Server.Problem(413,"TOO_LARGE"); }

    CtdbSnapshot {
        valid(version != null && version.matches("[A-Za-z0-9._-]{1,64}") && entries != null);
        limit(entries.size() <= 256); // bound the raw result too; never truncate it
        entries = List.copyOf(entries);
    }

    record Entry(long id, String toc, int crc32, int confidence, List<Integer> trackCrcs,
                 Integer stride, Integer npar, String syndrome) {
        Entry {
            if (trackCrcs != null) {
                valid(trackCrcs.size() <= 99);
                trackCrcs = List.copyOf(trackCrcs);
            }
        }

        void validate(String expectedToc, int trackCount) {
            valid(expectedToc.equals(toc) && (trackCrcs == null || trackCrcs.size()==trackCount));
            valid(id > 0 && confidence > 0 && (stride == null || stride > 0) && (npar == null || npar > 0));
            if (syndrome != null) {
                valid(npar != null);
                final int maxBytes = 128;
                limit(syndrome.length() <= (maxBytes+2)/3*4);
                int padding = syndrome.endsWith("==") ? 2 : syndrome.endsWith("=") ? 1 : 0;
                int decoded = syndrome.length()/4*3-padding;
                limit(decoded <= maxBytes);
                valid(syndrome.length()%4 == 0 && decoded == npar*2L);
                try { valid(Base64.getEncoder().encodeToString(Base64.getDecoder().decode(syndrome)).equals(syndrome)); }
                catch (IllegalArgumentException e) { throw new Server.Problem(502,"BAD_REFERENCE"); }
            }
        }
    }

    String xml(String id, String toc) {
        valid(id.equals(tocId));
        int trackCount = toc.split(":").length-1;
        var records = new LinkedHashMap<Long,Entry>();
        for (Entry entry : entries) {
            entry.validate(toc,trackCount);
            Entry previous = records.putIfAbsent(entry.id,entry);
            valid(previous == null || previous.equals(entry));
        }
        var hex = HexFormat.of();
        var xml = new StringBuilder("<ctdb xmlns=\"http://db.cuetools.net/ns/mmd-1.0#\">");
        for (Entry entry : records.values()) {
            xml.append("<entry id=\"").append(entry.id).append("\" toc=\"").append(toc)
                .append("\" crc32=\"").append(hex.toHexDigits(entry.crc32))
                .append("\" confidence=\"").append(entry.confidence).append('"');
            if (entry.trackCrcs != null) {
                var tracks = new StringJoiner(" ");
                for (int crc : entry.trackCrcs) tracks.add(hex.toHexDigits(crc));
                xml.append(" trackcrcs=\"").append(tracks).append('"');
            }
            if (entry.stride != null) xml.append(" stride=\"").append(entry.stride).append('"');
            if (entry.npar != null) xml.append(" npar=\"").append(entry.npar).append('"');
            if (entry.syndrome != null) xml.append(" syndrome=\"").append(entry.syndrome).append('"');
            xml.append("/>");
            // All attributes are ASCII (max 99 CRCs: 890 chars < 2048). Without compression
            // Android's 384 Ki-char limit is stricter than the 512 KiB wire and 1 MiB XML limits.
            limit(xml.length() + "</ctdb>".length() <= 384*1024);
        }
        return xml.append("</ctdb>").toString();
    }
}
