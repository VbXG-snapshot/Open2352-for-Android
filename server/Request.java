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
        switch (db) {
            case "ACCURATE_RIP" -> require(id.equals(accurateRip(toc)));
            case "CTDB" -> require(id.equals(ctdb(toc)));
            default -> throw new IllegalArgumentException();
        }
        return new Server.Disc(number("version"),db,id,toc);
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

    private static String accurateRip(List<Integer> toc) {
        int n = toc.size()-1, sum = 0, weighted = 0, digits = 0;
        for (int i=0; i<=n; i++) {
            int lba = toc.get(i);
            sum += lba;
            weighted += (i+1)*Math.max(1,lba);
            if (i<n) for (int t = lba/75+2; t>0; t/=10) digits += t%10;
        }
        int cddb = ((digits%255)<<24) | ((toc.getLast()/75 - toc.getFirst()/75)<<8) | n;
        return String.format(Locale.ROOT,"%03d-%08x-%08x-%08x",n,sum,weighted,cddb);
    }
}
