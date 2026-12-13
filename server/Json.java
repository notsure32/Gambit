package gambitserver;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Minimal JSON parser + stringifier (no external dependencies).
 * Parsed values: Map&lt;String,Object&gt;, List&lt;Object&gt;, String,
 * Long / Double, Boolean, null. Java 8 compatible.
 */
public final class Json {
    private Json() {}

    // ---------- parsing ----------
    public static Object parse(String s) {
        if (s == null) throw new IllegalArgumentException("Empty JSON");
        Parser p = new Parser(s);
        Object v = p.value();
        p.ws();
        if (!p.end()) throw new IllegalArgumentException("Trailing characters in JSON at " + p.pos);
        return v;
    }

    @SuppressWarnings("unchecked")
    public static Map<String, Object> parseObject(String s) {
        Object v = parse(s);
        if (!(v instanceof Map)) throw new IllegalArgumentException("JSON object expected");
        return (Map<String, Object>) v;
    }

    private static final class Parser {
        final String s; int pos;
        Parser(String s) { this.s = s; }
        boolean end() { return pos >= s.length(); }
        void ws() { while (!end()) { char c = s.charAt(pos); if (c==' '||c=='\n'||c=='\r'||c=='\t') pos++; else break; } }
        char peek() { ws(); if (end()) throw new IllegalArgumentException("Unexpected end of JSON"); return s.charAt(pos); }
        boolean eat(char c) { ws(); if (!end() && s.charAt(pos) == c) { pos++; return true; } return false; }
        void expect(char c) { if (!eat(c)) throw new IllegalArgumentException("Expected '" + c + "' at " + pos); }

        Object value() {
            char c = peek();
            if (c == '{') return object();
            if (c == '[') return array();
            if (c == '"') return string();
            if (c == 't') { literal("true"); return Boolean.TRUE; }
            if (c == 'f') { literal("false"); return Boolean.FALSE; }
            if (c == 'n') { literal("null"); return null; }
            return number();
        }
        void literal(String lit) {
            if (!s.startsWith(lit, pos)) throw new IllegalArgumentException("Bad literal at " + pos);
            pos += lit.length();
        }
        Map<String, Object> object() {
            expect('{');
            Map<String, Object> m = new LinkedHashMap<String, Object>();
            if (eat('}')) return m;
            while (true) {
                String k = string();
                expect(':');
                m.put(k, value());
                if (eat('}')) return m;
                expect(',');
            }
        }
        List<Object> array() {
            expect('[');
            List<Object> l = new ArrayList<Object>();
            if (eat(']')) return l;
            while (true) {
                l.add(value());
                if (eat(']')) return l;
                expect(',');
            }
        }
        String string() {
            expect('"');
            StringBuilder sb = new StringBuilder();
            while (true) {
                if (end()) throw new IllegalArgumentException("Unterminated JSON string");
                char c = s.charAt(pos++);
                if (c == '"') return sb.toString();
                if (c == '\\') {
                    if (end()) throw new IllegalArgumentException("Bad escape at end of JSON");
                    char e = s.charAt(pos++);
                    switch (e) {
                        case '"': sb.append('"'); break;
                        case '\\': sb.append('\\'); break;
                        case '/': sb.append('/'); break;
                        case 'b': sb.append('\b'); break;
                        case 'f': sb.append('\f'); break;
                        case 'n': sb.append('\n'); break;
                        case 'r': sb.append('\r'); break;
                        case 't': sb.append('\t'); break;
                        case 'u':
                            if (pos + 4 > s.length()) throw new IllegalArgumentException("Bad \\u escape");
                            sb.append((char) Integer.parseInt(s.substring(pos, pos + 4), 16));
                            pos += 4;
                            break;
                        default: throw new IllegalArgumentException("Bad escape '\\" + e + "'");
                    }
                } else sb.append(c);
            }
        }
        Object number() {
            int start = pos;
            if (!end() && s.charAt(pos) == '-') pos++;
            boolean floating = false;
            while (!end()) {
                char c = s.charAt(pos);
                if (c >= '0' && c <= '9') pos++;
                else if (c == '.' || c == 'e' || c == 'E' || c == '+' || c == '-') { floating = true; pos++; }
                else break;
            }
            if (start == pos) throw new IllegalArgumentException("Bad JSON value at " + pos);
            String n = s.substring(start, pos);
            try {
                if (!floating) {
                    try { return Long.valueOf(n); } catch (NumberFormatException e) { return Double.valueOf(n); }
                }
                return Double.valueOf(n);
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException("Bad JSON number '" + n + "'");
            }
        }
    }

    // ---------- stringifying ----------
    public static String stringify(Object v) {
        StringBuilder sb = new StringBuilder();
        write(sb, v);
        return sb.toString();
    }

    private static void write(StringBuilder sb, Object v) {
        if (v == null) { sb.append("null"); return; }
        if (v instanceof String) { writeString(sb, (String) v); return; }
        if (v instanceof Boolean) { sb.append(v.toString()); return; }
        if (v instanceof Number) {
            double d = ((Number) v).doubleValue();
            if (v instanceof Double || v instanceof Float) {
                if (Double.isNaN(d) || Double.isInfinite(d)) { sb.append("null"); return; }
                if (d == Math.floor(d) && Math.abs(d) < 1e15) sb.append(Long.toString((long) d));
                else sb.append(v.toString());
            } else sb.append(v.toString());
            return;
        }
        if (v instanceof Map) {
            sb.append('{');
            boolean first = true;
            for (Map.Entry<?, ?> e : ((Map<?, ?>) v).entrySet()) {
                if (!first) sb.append(',');
                first = false;
                writeString(sb, String.valueOf(e.getKey()));
                sb.append(':');
                write(sb, e.getValue());
            }
            sb.append('}');
            return;
        }
        if (v instanceof Iterable) {
            sb.append('[');
            boolean first = true;
            for (Object o : (Iterable<?>) v) {
                if (!first) sb.append(',');
                first = false;
                write(sb, o);
            }
            sb.append(']');
            return;
        }
        writeString(sb, String.valueOf(v));
    }

    private static void writeString(StringBuilder sb, String s) {
        sb.append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"': sb.append("\\\""); break;
                case '\\': sb.append("\\\\"); break;
                case '\b': sb.append("\\b"); break;
                case '\f': sb.append("\\f"); break;
                case '\n': sb.append("\\n"); break;
                case '\r': sb.append("\\r"); break;
                case '\t': sb.append("\\t"); break;
                default:
                    if (c < 0x20) sb.append(String.format("\\u%04x", (int) c));
                    else sb.append(c);
            }
        }
        sb.append('"');
    }

    // ---------- typed accessors ----------
    public static String str(Map<String, Object> m, String key) {
        Object v = m == null ? null : m.get(key);
        return v instanceof String ? (String) v : null;
    }
    public static double num(Map<String, Object> m, String key, double def) {
        Object v = m == null ? null : m.get(key);
        return v instanceof Number ? ((Number) v).doubleValue() : def;
    }
    public static boolean bool(Map<String, Object> m, String key, boolean def) {
        Object v = m == null ? null : m.get(key);
        return v instanceof Boolean ? (Boolean) v : def;
    }
}
