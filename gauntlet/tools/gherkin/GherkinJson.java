package gauntlet.tools.gherkin;

import java.io.*;
import java.lang.reflect.*;
import java.math.*;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.*;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.regex.*;
import java.util.stream.Stream;
import java.util.zip.*;
import javax.xml.parsers.*;
import org.w3c.dom.*;

@SuppressWarnings("unused")
final class GherkinJson {
    private GherkinJson() {
    }

    /** A reader for one line of NDJSON - the tool has no dependencies. Objects become maps (in their order), arrays
     *  lists, numbers BigDecimal, true/false Boolean, null {@link #NULL}. Anything that is not JSON throws. */
    static final class Json {
        static final Object NULL = new Object();
        private final String text;
        private int at;

        private Json(String text) {
            this.text = text;
        }

        static Object parse(String text) {
            Json json = new Json(text);
            Object value = json.value(0);
            json.space();
            if (json.at < text.length()) {
                throw json.error("text after the value");
            }
            return value;
        }

        @SuppressWarnings("unchecked")
        static Map<String, Object> object(Object value, String what) {
            if (value instanceof Map<?, ?>) {
                return (Map<String, Object>) value;
            }
            throw new IllegalArgumentException(what + " is not a JSON object");
        }

        @SuppressWarnings("unchecked")
        static List<Object> list(Object value, String what) {
            if (value instanceof List<?>) {
                return (List<Object>) value;
            }
            throw new IllegalArgumentException(what + " is not a JSON array");
        }

        static String string(Object value, String what) {
            if (value instanceof String s) {
                return s;
            }
            throw new IllegalArgumentException(what + " is not a JSON string");
        }

        static String text(Map<String, Object> object, String key) {
            return string(object.get(key), key);
        }

        /** A Cucumber timestamp {"seconds": s, "nanos": n} in nanoseconds since the epoch. */
        static long nanos(Map<String, Object> object, String key) {
            Map<String, Object> timestamp = object(object.get(key), key);
            if (!(timestamp.get("seconds") instanceof BigDecimal seconds) || !(timestamp.get("nanos") instanceof BigDecimal nanos)) {
                throw new IllegalArgumentException(key + " has no seconds and nanos");
            }
            return Math.addExact(Math.multiplyExact(seconds.longValueExact(), 1_000_000_000L), nanos.longValueExact());
        }

        private Object value(int depth) {
            if (depth > 512) {
                throw error("nested too deeply");
            }
            space();
            if (at >= text.length()) {
                throw error("a value is missing");
            }
            char c = text.charAt(at);
            if (c == '{') {
                Map<String, Object> map = new LinkedHashMap<>();
                at++;
                space();
                if (skip('}')) {
                    return map;
                }
                do {
                    space();
                    String key = string();
                    space();
                    expect(':');
                    map.put(key, value(depth + 1));
                    space();
                } while (skip(','));
                expect('}');
                return map;
            }
            if (c == '[') {
                List<Object> list = new ArrayList<>();
                at++;
                space();
                if (skip(']')) {
                    return list;
                }
                do {
                    list.add(value(depth + 1));
                    space();
                } while (skip(','));
                expect(']');
                return list;
            }
            if (c == '"') {
                return string();
            }
            for (String word : List.of("true", "false", "null")) {
                if (text.startsWith(word, at)) {
                    at += word.length();
                    return word.equals("null") ? NULL : Boolean.valueOf(word);
                }
            }
            Matcher number = NUMBER.matcher(text).region(at, text.length());
            if (!number.lookingAt()) {
                throw error("not a JSON value");
            }
            at = number.end();
            return new BigDecimal(number.group());
        }

        static final Pattern NUMBER = Pattern.compile("-?(?:0|[1-9]\\d*)(?:\\.\\d+)?(?:[eE][+-]?\\d+)?");

        private String string() {
            expect('"');
            StringBuilder sb = new StringBuilder();
            while (at < text.length()) {
                char c = text.charAt(at++);
                if (c == '"') {
                    return sb.toString();
                }
                if (c < 0x20) {
                    throw error("a control character in a string");
                }
                if (c != '\\') {
                    sb.append(c);
                    continue;
                }
                if (at >= text.length()) {
                    break;
                }
                char e = text.charAt(at++);
                switch (e) {
                    case '"', '\\', '/' -> sb.append(e);
                    case 'b' -> sb.append('\b');
                    case 'f' -> sb.append('\f');
                    case 'n' -> sb.append('\n');
                    case 'r' -> sb.append('\r');
                    case 't' -> sb.append('\t');
                    case 'u' -> {
                        if (at + 4 > text.length() || !text.substring(at, at + 4).matches("[0-9a-fA-F]{4}")) {
                            throw error("a broken \\u escape");
                        }
                        sb.append((char) Integer.parseInt(text.substring(at, at + 4), 16));
                        at += 4;
                    }
                    default -> throw error("an unknown escape \\" + e);
                }
            }
            throw error("an unterminated string");
        }

        private void space() {
            while (at < text.length() && " \t\r\n".indexOf(text.charAt(at)) >= 0) {
                at++;
            }
        }

        /** Moves past {@code c} when it is next. */
        private boolean skip(char c) {
            if (at < text.length() && text.charAt(at) == c) {
                at++;
                return true;
            }
            return false;
        }

        private void expect(char c) {
            if (!skip(c)) {
                throw error("'" + c + "' expected");
            }
        }

        private IllegalArgumentException error(String what) {
            return new IllegalArgumentException("not JSON at column " + (at + 1) + ": " + what);
        }
    }
}
