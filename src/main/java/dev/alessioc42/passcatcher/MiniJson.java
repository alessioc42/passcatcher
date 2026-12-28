package dev.alessioc42.passcatcher;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Minimal, dependency-free RFC 8259 JSON parser, serializer, and pretty-printer.
 * Preserves object key insertion order and enforces a max nesting depth.
 */
public final class MiniJson {
    private static final int MAX_DEPTH = 64;
    private static final int MAX_COLLECTION_ITEMS = 2048;
    private static final int MAX_TOTAL_NODES = 16384;

    private final String src;
    private int pos;
    private int nodeCount;

    private MiniJson(String src) {
        this.src = src;
        this.pos = 0;
    }

    public static Object parse(String json) {
        if (json == null) {
            throw new IllegalArgumentException("JSON input is null");
        }
        // Strip optional UTF-8 BOM
        if (!json.isEmpty() && json.charAt(0) == '\uFEFF') {
            json = json.substring(1);
        }
        MiniJson parser = new MiniJson(json);
        parser.skipWs();
        Object value = parser.readValue(0);
        parser.skipWs();
        if (parser.pos != parser.src.length()) {
            throw parser.error("Unexpected trailing character");
        }
        return value;
    }

    @SuppressWarnings("unchecked")
    public static Map<String, Object> parseObject(String json) {
        Object v = parse(json);
        if (!(v instanceof Map)) {
            throw new IllegalArgumentException("Expected JSON object");
        }
        return (Map<String, Object>) v;
    }

    public static String stringify(Object value) {
        return stringify(value, Integer.MAX_VALUE);
    }

    static String stringify(Object value, int limit) {
        StringBuilder sb = new StringBuilder();
        writeValue(sb, value, 0, false, limit);
        if (sb.length() > limit) throw new IllegalArgumentException("Serialized JSON too large");
        return sb.toString();
    }

    public static String prettyPrint(Object value) {
        StringBuilder sb = new StringBuilder();
        writeValue(sb, value, 0, true, Integer.MAX_VALUE);
        return sb.toString();
    }

    public static String prettyPrint(String json) {
        return prettyPrint(parse(json));
    }

    @SuppressWarnings("unchecked")
    public static Map<String, Object> asObject(Object v) {
        return v instanceof Map ? (Map<String, Object>) v : null;
    }

    @SuppressWarnings("unchecked")
    public static List<Object> asArray(Object v) {
        return v instanceof List ? (List<Object>) v : null;
    }

    public static String asString(Object v) {
        if (v == null) return null;
        if (v instanceof String) return (String) v;
        if (v instanceof Number || v instanceof Boolean) return String.valueOf(v);
        return null;
    }

    public static Long asLong(Object v) {
        if (v instanceof Number) return ((Number) v).longValue();
        if (v instanceof String) {
            try {
                return Long.parseLong(((String) v).trim());
            } catch (NumberFormatException ignored) {
                return null;
            }
        }
        return null;
    }

    public static String getString(Map<String, Object> map, String key) {
        return map == null ? null : asString(map.get(key));
    }

    public static Map<String, Object> getObject(Map<String, Object> map, String key) {
        return map == null ? null : asObject(map.get(key));
    }

    public static List<Object> getArray(Map<String, Object> map, String key) {
        return map == null ? null : asArray(map.get(key));
    }

    private Object readValue(int depth) {
        if (depth > MAX_DEPTH) {
            throw error("JSON nesting depth exceeded " + MAX_DEPTH);
        }
        if (++nodeCount > MAX_TOTAL_NODES) {
            throw error("JSON node count exceeded " + MAX_TOTAL_NODES);
        }
        skipWs();
        if (pos >= src.length()) {
            throw error("Unexpected end of JSON");
        }
        char c = src.charAt(pos);
        switch (c) {
            case '{': return readObject(depth + 1);
            case '[': return readArray(depth + 1);
            case '"': return readString();
            case 't': return readLiteral("true", Boolean.TRUE);
            case 'f': return readLiteral("false", Boolean.FALSE);
            case 'n': return readLiteral("null", null);
            default:
                if (c == '-' || (c >= '0' && c <= '9')) {
                    return readNumber();
                }
                throw error("Unexpected character: " + c);
        }
    }

    private Map<String, Object> readObject(int depth) {
        expect('{');
        Map<String, Object> map = new LinkedHashMap<>();
        skipWs();
        if (pos < src.length() && src.charAt(pos) == '}') {
            pos++;
            return map;
        }
        while (true) {
            if (map.size() >= MAX_COLLECTION_ITEMS) {
                throw error("JSON object entry count exceeded " + MAX_COLLECTION_ITEMS);
            }
            skipWs();
            if (pos >= src.length() || src.charAt(pos) != '"') {
                throw error("Expected string key in object");
            }
            String key = readString();
            skipWs();
            expect(':');
            Object val = readValue(depth);
            map.put(key, val);
            skipWs();
            if (pos >= src.length()) {
                throw error("Unterminated object");
            }
            char c = src.charAt(pos++);
            if (c == '}') return map;
            if (c != ',') throw error("Expected ',' or '}' in object");
        }
    }

    private List<Object> readArray(int depth) {
        expect('[');
        List<Object> list = new ArrayList<>();
        skipWs();
        if (pos < src.length() && src.charAt(pos) == ']') {
            pos++;
            return list;
        }
        while (true) {
            if (list.size() >= MAX_COLLECTION_ITEMS) {
                throw error("JSON array length exceeded " + MAX_COLLECTION_ITEMS);
            }
            list.add(readValue(depth));
            skipWs();
            if (pos >= src.length()) {
                throw error("Unterminated array");
            }
            char c = src.charAt(pos++);
            if (c == ']') return list;
            if (c != ',') throw error("Expected ',' or ']' in array");
        }
    }

    private String readString() {
        expect('"');
        StringBuilder sb = new StringBuilder();
        while (pos < src.length()) {
            char c = src.charAt(pos++);
            if (sb.length() > 524288) throw error("JSON string too long");
            if (c == '"') return sb.toString();
            if (c == '\\') {
                if (pos >= src.length()) throw error("Unterminated escape");
                char e = src.charAt(pos++);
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
                        if (pos + 4 > src.length()) throw error("Incomplete unicode escape");
                        String hex = src.substring(pos, pos + 4);
                        if (!isAllHex(hex)) {
                            throw error("Invalid unicode escape: \\u" + hex);
                        }
                        sb.append((char) Integer.parseInt(hex, 16));
                        pos += 4;
                        break;
                    default:
                        throw error("Invalid escape sequence: \\" + e);
                }
            } else if (c < 0x20) {
                throw error("Unescaped control character in string");
            } else {
                sb.append(c);
            }
        }
        throw error("Unterminated string");
    }

    private Object readLiteral(String literal, Object value) {
        if (src.startsWith(literal, pos)) {
            pos += literal.length();
            return value;
        }
        throw error("Expected " + literal);
    }

    private Number readNumber() {
        int start = pos;
        if (src.charAt(pos) == '-') pos++;
        if (pos >= src.length()) throw error("Invalid number");
        char first = src.charAt(pos);
        if (first == '0') {
            pos++;
        } else if (first >= '1' && first <= '9') {
            while (pos < src.length() && isDigit(src.charAt(pos))) pos++;
        } else {
            throw error("Invalid number");
        }
        boolean isFloat = false;
        if (pos < src.length() && src.charAt(pos) == '.') {
            isFloat = true;
            pos++;
            if (pos >= src.length() || !isDigit(src.charAt(pos))) throw error("Invalid fraction");
            while (pos < src.length() && isDigit(src.charAt(pos))) pos++;
        }
        if (pos < src.length() && (src.charAt(pos) == 'e' || src.charAt(pos) == 'E')) {
            isFloat = true;
            pos++;
            if (pos < src.length() && (src.charAt(pos) == '+' || src.charAt(pos) == '-')) pos++;
            if (pos >= src.length() || !isDigit(src.charAt(pos))) throw error("Invalid exponent");
            while (pos < src.length() && isDigit(src.charAt(pos))) pos++;
        }
        String num = src.substring(start, pos);
        try {
            if (num.length() > 256) throw error("Number too long");
            if (isFloat) return new java.math.BigDecimal(num);
            return Long.parseLong(num);
        } catch (NumberFormatException ex) {
            return new java.math.BigInteger(num);
        }
    }

    private void skipWs() {
        while (pos < src.length()) {
            char c = src.charAt(pos);
            if (c == ' ' || c == '\t' || c == '\r' || c == '\n') pos++;
            else break;
        }
    }

    private void expect(char expected) {
        if (pos >= src.length() || src.charAt(pos) != expected) {
            throw error("Expected '" + expected + "'");
        }
        pos++;
    }

    private static boolean isDigit(char c) {
        return c >= '0' && c <= '9';
    }

    private static boolean isAllHex(String s) {
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            boolean ok = (c >= '0' && c <= '9')
                    || (c >= 'a' && c <= 'f')
                    || (c >= 'A' && c <= 'F');
            if (!ok) return false;
        }
        return true;
    }

    private IllegalArgumentException error(String message) {
        return new IllegalArgumentException(message + " at position " + pos);
    }

    private static void writeValue(StringBuilder sb, Object value, int indent, boolean pretty, int limit) {
        if (sb.length() > limit) throw new IllegalArgumentException("Serialized JSON too large");
        if (value == null) {
            sb.append("null");
        } else if (value instanceof Boolean) {
            sb.append(value);
        } else if (value instanceof java.math.BigInteger || value instanceof java.math.BigDecimal) {
            sb.append(value);
        } else if (value instanceof Number) {
            double d = ((Number) value).doubleValue();
            if (Double.isNaN(d) || Double.isInfinite(d)) {
                sb.append("null");
            } else {
                sb.append(value);
            }
        } else if (value instanceof String) {
            writeString(sb, (String) value, limit);
        } else if (value instanceof Map) {
            Map<?, ?> map = (Map<?, ?>) value;
            if (map.isEmpty()) {
                sb.append("{}");
                return;
            }
            sb.append('{');
            boolean first = true;
            for (Map.Entry<?, ?> e : map.entrySet()) {
                if (!first) sb.append(',');
                first = false;
                if (pretty) {
                    sb.append('\n');
                    appendIndent(sb, indent + 1);
                }
                writeString(sb, String.valueOf(e.getKey()), limit);
                sb.append(pretty ? ": " : ":");
                writeValue(sb, e.getValue(), indent + 1, pretty, limit);
            }
            if (pretty) {
                sb.append('\n');
                appendIndent(sb, indent);
            }
            sb.append('}');
        } else if (value instanceof List) {
            List<?> list = (List<?>) value;
            if (list.isEmpty()) {
                sb.append("[]");
                return;
            }
            sb.append('[');
            boolean first = true;
            for (Object item : list) {
                if (!first) sb.append(',');
                first = false;
                if (pretty) {
                    sb.append('\n');
                    appendIndent(sb, indent + 1);
                }
                writeValue(sb, item, indent + 1, pretty, limit);
            }
            if (pretty) {
                sb.append('\n');
                appendIndent(sb, indent);
            }
            sb.append(']');
        } else {
            writeString(sb, String.valueOf(value), limit);
        }
    }

    private static void writeString(StringBuilder sb, String s, int limit) {
        sb.append('"');
        for (int i = 0; i < s.length(); i++) {
            if (sb.length() >= limit) throw new IllegalArgumentException("Serialized JSON too large");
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
                    if (c < 0x20) {
                        sb.append(String.format("\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
            }
        }
        sb.append('"');
    }

    private static void appendIndent(StringBuilder sb, int level) {
        for (int i = 0; i < level; i++) sb.append("  ");
    }
}
