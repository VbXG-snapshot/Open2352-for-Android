// SPDX-License-Identifier: Apache-2.0
import java.util.*;
import java.util.regex.Pattern;

// Closed wire grammar: ASCII identifiers, integers, booleans and one flat integer array.
// No coercion, escapes, nested objects, duplicate keys or unconsumed fields.
final class Request {
    private static final Pattern TOKEN = Pattern.compile("\"[a-zA-Z0-9._~-]{1,128}\"|true|false|-?(?:0|[1-9][0-9]{0,17})|[\\[\\]{},:]");
    private final Map<String,Object> fields = new TreeMap<>();
    private final String text;
    private int pos;

    Request(String text) {
        this.text = text;
        require(next().equals("{"));
        String separator;
        do {
            String key = unquote(next());
            require(next().equals(":"));
            String token = next();
            Object value = switch (token) {
                case "true", "false" -> Boolean.valueOf(token);
                case "[" -> array();
                default -> token.startsWith("\"") ? unquote(token) : Long.valueOf(token);
            };
            require(fields.put(key,value) == null);
            separator = next();
        } while (separator.equals(","));
        require(separator.equals("}") && pos == text.length());
    }

    private String next() {
        while (pos < text.length() && " \n\t\r".indexOf(text.charAt(pos)) >= 0) pos++;
        var matcher = TOKEN.matcher(text).region(pos,text.length());
        require(matcher.lookingAt());
        pos = matcher.end();
        while (pos < text.length() && " \n\t\r".indexOf(text.charAt(pos)) >= 0) pos++;
        return matcher.group();
    }

    private static String unquote(String token) {
        require(token.startsWith("\""));
        return token.substring(1,token.length()-1);
    }

    private List<Integer> array() {
        var values = new ArrayList<Integer>();
        String separator;
        do {
            int lba = Integer.parseInt(next());
            require(lba >= 0 && lba <= 450000 && values.size() < 100 && (values.isEmpty() || lba > values.getLast()));
            values.add(lba);
            separator = next();
        } while (separator.equals(","));
        require(separator.equals("]") && values.size() >= 2);
        return List.copyOf(values);
    }

    static void require(boolean condition) {
        if (!condition) throw new IllegalArgumentException();
    }

    void schema(String keys) {
        require(fields.keySet().equals(Set.of(keys.split(" "))) && number("version") == 1);
    }

    String string(String key) {
        require(fields.get(key) instanceof String);
        return (String) fields.get(key);
    }

    String hash(String key) {
        String hash = string(key);
        require(hash.matches("[a-f0-9]{64}"));
        return hash;
    }

    long number(String key) {
        require(fields.get(key) instanceof Long);
        return (long) fields.get(key);
    }

    boolean yes(String key) { return Boolean.TRUE.equals(fields.get(key)); }
    String canonical() { return fields.toString(); }

    @SuppressWarnings("unchecked")
    Server.Disc disc() {
        require(fields.get("toc") instanceof List<?>);
        var toc = (List<Integer>)fields.get("toc");
        String db = string("database"), id = string("discId");
        require(db.equals("CTDB") && id.equals(ctdb(toc)));
        return new Server.Disc(number("version"),db,id,toc);
    }

    // v2 accepts only canonical, absolute audio INDEX 01 sectors and lead-out.
    // Never decode a URI, take a client-supplied ID, or normalize an initial gap.
    static String snapshotId(String toc) {
        String[] sectors = toc.split(":",-1);
        require(sectors.length >= 2 && sectors.length <= 100 && sectors[0].equals("0"));
        var layout = new ArrayList<Integer>();
        layout.add(0);
        for (int i=1; i<sectors.length; i++) {
            require(sectors[i].matches("[1-9][0-9]{0,5}"));
            int lba = Integer.parseInt(sectors[i]);
            require(lba > layout.getLast() && lba <= 450000);
            layout.add(lba);
        }
        return ctdb(layout);
    }

    // CUETools TOCID: 100 uppercase hex slots relative to track one, including lead-out.
    private static String ctdb(List<Integer> toc) {
        var slots = new StringBuilder(800);
        for (int i=1; i<toc.size(); i++) slots.append(String.format(Locale.ROOT,"%08X",toc.get(i)-toc.getFirst()));
        slots.append("0".repeat(800-slots.length()));
        try {
            byte[] id = java.security.MessageDigest.getInstance("SHA-1").digest(slots.toString().getBytes(java.nio.charset.StandardCharsets.US_ASCII));
            return Base64.getEncoder().encodeToString(id).replace('+','.').replace('/','_').replace('=','-');
        } catch (java.security.NoSuchAlgorithmException e) { throw new AssertionError(e); }
    }
}
