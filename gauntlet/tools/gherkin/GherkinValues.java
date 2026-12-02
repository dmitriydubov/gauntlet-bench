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

import static gauntlet.tools.gherkin.GherkinModel.*;
import static gauntlet.tools.gherkin.GherkinIo.*;
import static gauntlet.tools.gherkin.GherkinParser.*;
import static gauntlet.tools.gherkin.GherkinGenerator.*;
import static gauntlet.tools.gherkin.GherkinJson.*;
import static gauntlet.tools.gherkin.GherkinStreams.*;
import static gauntlet.tools.gherkin.GherkinSlowest.*;
import static gauntlet.tools.gherkin.GherkinShardRunner.*;
import static gauntlet.tools.gherkin.GherkinGlue.*;
import static gauntlet.tools.gherkin.GherkinVerdict.*;
import static gauntlet.tools.gherkin.GherkinCensus.*;
import static gauntlet.tools.gherkin.GherkinBytecode.*;
import static gauntlet.tools.gherkin.GherkinGlueImpact.*;

@SuppressWarnings("unused")
final class GherkinValues {
    private GherkinValues() {
    }

    // ---------------------------------------------------------------- value mutation (APS rules)

    static final Pattern INTEGER = Pattern.compile("[+-]?\\d+");
    static final Pattern DECIMAL = Pattern.compile("[+-]?\\d+\\.\\d+");
    static final Pattern COMMA_DECIMAL = Pattern.compile("[+-]?\\d+,\\d+");
    static final Pattern DATE = Pattern.compile("\\d{4}-\\d{2}-\\d{2}");
    static final Pattern TIME = Pattern.compile("(\\d{2}:\\d{2})(:\\d{2})?");
    static final Pattern DATE_TIME = Pattern.compile(
            "(\\d{4}-\\d{2}-\\d{2})([T ])(\\d{2}:\\d{2})(:\\d{2})?(\\.\\d{1,9})?(Z|[+-]\\d{2}:?\\d{2})?");
    static final Pattern SHORT_DURATION = Pattern.compile("(\\d+)(ms|s|m|h|d)");

    static String mutate(String value, Random rnd) {
        String t = value.trim();
        if (COMMA_DECIMAL.matcher(t).matches()) {   // Russian-style decimal: 1,5 / 750,50
            return mutateDecimal(t.replace(',', '.'), rnd).replace('.', ',');
        }
        if (t.contains(",")) {
            String[] items = t.split(",", -1);
            int pick = rnd.nextInt(items.length);
            List<String> result = new ArrayList<>();
            for (int i = 0; i < items.length; i++) {
                String item = items[i].trim();
                result.add(i == pick ? mutate(item, rnd) : item);
            }
            return String.join(", ", result);
        }
        String lower = t.toLowerCase();
        if (lower.equals("true") || lower.equals("false")) {
            return lower.equals("true") ? "false" : "true";
        }
        if (lower.equals("null") || lower.equals("nil") || lower.equals("none")) {
            return dither(t, rnd);
        }
        if (INTEGER.matcher(t).matches()) {
            return mutateInteger(t, rnd);
        }
        if (DECIMAL.matcher(t).matches()) {
            return mutateDecimal(t, rnd);
        }
        String temporal = mutateTemporal(t, rnd);
        if (temporal != null) {
            return temporal;
        }
        return dither(value, rnd);
    }

    static int delta(Random rnd) {
        int d = 1 + rnd.nextInt(9);
        return rnd.nextBoolean() ? d : -d;
    }

    static String mutateInteger(String t, Random rnd) {
        BigInteger v = new BigInteger(t.startsWith("+") ? t.substring(1) : t);
        int d = delta(rnd);
        BigInteger r = v.add(BigInteger.valueOf(d));
        if (v.signum() >= 0 && r.signum() < 0) {
            r = v.add(BigInteger.valueOf(Math.abs(d)));
        }
        String s = r.toString();
        String digits = t.replaceFirst("^[+-]", "");
        if (digits.length() > 1 && digits.startsWith("0") && r.signum() >= 0) {
            s = "0".repeat(Math.max(0, digits.length() - s.length())) + s;
        }
        return s;
    }

    static String mutateDecimal(String t, Random rnd) {
        BigDecimal v = new BigDecimal(t.startsWith("+") ? t.substring(1) : t);
        int scale = v.scale();
        BigDecimal step = BigDecimal.valueOf(1 + rnd.nextInt(99)).movePointLeft(scale);
        BigDecimal r = rnd.nextBoolean() ? v.add(step) : v.subtract(step);
        if (v.signum() >= 0 && r.signum() < 0) {
            r = v.add(step);
        }
        return r.setScale(scale).toPlainString();
    }

    static String mutateTemporal(String t, Random rnd) {
        try {
            if (DATE.matcher(t).matches()) {
                return LocalDate.parse(t).plusDays(delta(rnd) * 3L).toString();
            }
            Matcher tm = TIME.matcher(t);
            if (tm.matches()) {
                boolean seconds = tm.group(2) != null;
                LocalTime lt = LocalTime.parse(t);
                return seconds ? lt.plusSeconds(delta(rnd) * 7L).format(DateTimeFormatter.ofPattern("HH:mm:ss"))
                        : lt.plusMinutes(delta(rnd) * 7L).format(DateTimeFormatter.ofPattern("HH:mm"));
            }
            Matcher dt = DATE_TIME.matcher(t);
            if (dt.matches()) {
                boolean seconds = dt.group(4) != null;
                LocalDateTime ldt = LocalDateTime.parse(dt.group(1) + "T" + dt.group(3) + (seconds ? dt.group(4) : ":00"));
                LocalDateTime shifted = seconds ? ldt.plusSeconds(delta(rnd) * 7L) : ldt.plusMinutes(delta(rnd) * 7L);
                String time = shifted.format(DateTimeFormatter.ofPattern(seconds ? "HH:mm:ss" : "HH:mm"));
                return shifted.toLocalDate() + dt.group(2) + time + (dt.group(5) == null ? "" : dt.group(5))
                        + (dt.group(6) == null ? "" : dt.group(6));
            }
            if (t.startsWith("P") || t.startsWith("-P")) {
                if (t.contains("T")) {
                    Duration d = Duration.parse(t);
                    Duration r = d.toMinutes() >= 1 ? d.plusMinutes(delta(rnd)) : d.plusSeconds(delta(rnd));
                    return (r.isNegative() || r.isZero() ? d.plusMinutes(Math.abs(delta(rnd))) : r).toString();
                }
                Period p = Period.parse(t);
                Period r = p.plusDays(delta(rnd));
                return (r.isNegative() ? p.plusDays(1 + rnd.nextInt(9)) : r).toString();
            }
            Matcher sd = SHORT_DURATION.matcher(t);
            if (sd.matches()) {
                long n = Long.parseLong(sd.group(1));
                long r = n + delta(rnd);
                return (r < 0 ? n + 1 + rnd.nextInt(9) : r) + sd.group(2);
            }
        } catch (RuntimeException notTemporal) {
            return null;
        }
        return null;
    }

    static String dither(String s, Random rnd) {
        if (s.isEmpty()) {
            return "x";
        }
        int[] cp = s.codePoints().toArray();       // an emoji is one code point but two chars: never split it
        for (int attempt = 0; attempt < 32; attempt++) {
            int i = rnd.nextInt(cp.length);
            int c = cp[i];
            String r = switch (rnd.nextInt(4)) {
                case 0 -> text(cp, 0, i) + similar(c, rnd) + text(cp, i + 1, cp.length);
                case 1 -> i + 1 < cp.length ? text(cp, 0, i) + text(cp, i + 1, i + 2) + text(cp, i, i + 1)
                        + text(cp, i + 2, cp.length) : s;
                case 2 -> text(cp, 0, i) + similar(c, rnd) + text(cp, i, cp.length);
                default -> cp.length > 1 ? text(cp, 0, i) + text(cp, i + 1, cp.length) : s;
            };
            if (!r.equals(s) && !r.isBlank()) {
                return r;
            }
        }
        return s + "x";
    }

    static String text(int[] codePoints, int from, int to) {
        return new String(codePoints, from, to - from);
    }

    static char similar(int c, Random rnd) {
        if (c >= 'a' && c <= 'z') {
            return (char) ('a' + rnd.nextInt(26));
        }
        if (c >= 'A' && c <= 'Z') {
            return (char) ('A' + rnd.nextInt(26));
        }
        if (c >= 'а' && c <= 'я') {
            return (char) ('а' + rnd.nextInt(32));
        }
        if (c >= 'А' && c <= 'Я') {
            return (char) ('А' + rnd.nextInt(32));
        }
        if (c >= '0' && c <= '9') {
            return (char) ('0' + rnd.nextInt(10));
        }
        return (char) ('a' + rnd.nextInt(26));
    }
}
