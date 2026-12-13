package io.knowledgebot;

import java.text.Normalizer;
import java.util.List;
import java.util.Set;
import java.util.function.Function;
import java.util.regex.MatchResult;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

final class NumericEvidence {
    private static final String DECIMAL = "[0-9]+(?:\\.[0-9]+)?";
    private static final String TIME_UNIT = "(?:工作日|分钟|小时|秒钟?|天|周|月|年)";
    private static final String RATE = "[+-]?" + DECIMAL + "[%‰]";
    private static final String SUSTAINED = "(?:连续|持续|维持|保持)\\s*("
            + DECIMAL + "\\s*(?:个\\s*)?" + TIME_UNIT + ")";
    private static final Pattern NUMBER = Pattern.compile("[0-9]+(?:[.:][0-9]+)*(?:[%‰])?");
    private static final Pattern TIME_QUANTITY = Pattern.compile(
            "(?<![0-9.:])(" + DECIMAL + ")\\s*(?:个\\s*)?(" + TIME_UNIT + ")");
    private static final Pattern RECURRING_INTERVAL = Pattern.compile(
            "(?:每(?:隔)?|间隔(?:为|是)?)\\s*(" + DECIMAL + ")\\s*(?:个\\s*)?(" + TIME_UNIT + ")");
    private static final Pattern RELATIVE_TIMING = Pattern.compile(
            "(" + DECIMAL + ")(?:个)?(工作日|分钟|小时|秒|天|周|月|年)(以内|以前|之前|以后|之后|内|前|后)");
    private static final Pattern RATE_THRESHOLD = Pattern.compile(
            "(?:" + SUSTAINED + "\\s*(?:(?:且|并且?)\\s*)?)?"
            + "(?:(不超过|未超过|不得超过|不高于|不大于|至多|小于等于|不低于|不小于|不少于|至少|大于等于|"
            + "未达到|达到|超过|高于|大于|低于|小于|少于|不足|等于|>=|<=|[><≥≤=])\\s*(" + RATE + ")"
            + "|(?<![0-9.])(" + RATE + ")\\s*(及以上|或以上|及以下|或以下|以上|以下|以内))"
            + "(?:\\s*(?:(?:且|并且?)\\s*)?" + SUSTAINED + ")?");
    private static final Pattern GROUPING_COMMA = Pattern.compile("(?<=[0-9]),(?=[0-9]{3}(?:[^0-9]|$))");
    private static final Pattern NUMERIC_SEPARATOR = Pattern.compile("(?<=[0-9])\\h*([:.])\\h*(?=[0-9])");
    private static final Pattern RATE_SPACE = Pattern.compile("(?<=[0-9])\\h+([%‰])");
    private static final Pattern SPACES = Pattern.compile("\\s+");

    private NumericEvidence() {}

    static boolean conflicts(String answer, List<String> excerpts) {
        String draft = normalize(answer);
        var sources = excerpts.stream().map(NumericEvidence::normalize).toList();
        return unsupported(draft, sources, text -> NUMBER.matcher(text).results().map(MatchResult::group))
                || unsupported(draft, sources, NumericEvidence::timeQuantities)
                || unsupported(draft, sources, NumericEvidence::rateThresholds)
                || dropsRecurringInterval(draft, sources)
                || reversesRelativeTiming(draft, sources);
    }

    private static <T> boolean unsupported(String draft, List<String> sources, Function<String, Stream<T>> read) {
        var claims = read.apply(draft).toList();
        if (claims.isEmpty()) {
            return false;
        }
        Set<T> facts = sources.stream().flatMap(read).collect(Collectors.toSet());
        return !facts.containsAll(claims);
    }

    private static Stream<String> timeQuantities(String text) {
        return readTimeQuantities(TIME_QUANTITY, text);
    }

    private static Stream<String> readTimeQuantities(Pattern pattern, String text) {
        return pattern.matcher(text).results().map(NumericEvidence::timeQuantity);
    }

    private static String timeQuantity(MatchResult match) {
        return match.group(1) + match.group(2).replace("秒钟", "秒");
    }

    private static Stream<String> nonRecurringQuantities(String text) {
        var recurring = RECURRING_INTERVAL.matcher(text).results().map(match -> match.start(1)).collect(Collectors.toSet());
        return TIME_QUANTITY.matcher(text).results()
                .filter(match -> !recurring.contains(match.start(1))).map(NumericEvidence::timeQuantity);
    }

    private static Stream<RateThreshold> rateThresholds(String text) {
        return RATE_THRESHOLD.matcher(text).results().map(match -> {
            String leadingRelation = match.group(2);
            String duration = match.group(1) != null ? match.group(1) : match.group(6);
            String rate = leadingRelation == null ? match.group(4) : match.group(3);
            Relation relation = relation(leadingRelation == null ? match.group(5) : leadingRelation);
            return new RateThreshold(rate, relation, duration == null ? ""
                    : compact(duration).replace("个", "").replace("秒钟", "秒"));
        });
    }

    private static Relation relation(String wording) {
        return switch (wording) {
            case "不超过", "未超过", "不得超过", "不高于", "不大于", "至多", "小于等于", "<=", "≤",
                    "以下", "及以下", "或以下", "以内" -> Relation.AT_MOST;
            case "不低于", "不小于", "不少于", "至少", "大于等于", "达到", ">=", "≥",
                    "以上", "及以上", "或以上" -> Relation.AT_LEAST;
            case "未达到", "低于", "小于", "少于", "不足", "<" -> Relation.BELOW;
            case "超过", "高于", "大于", ">" -> Relation.ABOVE;
            case "等于", "=" -> Relation.EQUAL;
            default -> throw new IllegalArgumentException("Unrecognized comparison");
        };
    }

    private static String normalize(String text) {
        String normalized = Normalizer.normalize(text, Normalizer.Form.NFKC);
        normalized = TextSearch.keepContextCodes(normalized, Set.of());
        normalized = GROUPING_COMMA.matcher(normalized).replaceAll("");
        normalized = NUMERIC_SEPARATOR.matcher(normalized).replaceAll("$1");
        return RATE_SPACE.matcher(normalized).replaceAll("$1");
    }

    private static String compact(String text) {
        return SPACES.matcher(text).replaceAll("");
    }

    private static boolean dropsRecurringInterval(String draft, List<String> sources) {
        Set<String> recurring = sources.stream().flatMap(source -> readTimeQuantities(RECURRING_INTERVAL, source))
                .collect(Collectors.toSet());
        if (recurring.isEmpty()) {
            return false;
        }
        Set<String> unqualified = nonRecurringQuantities(draft).filter(recurring::contains).collect(Collectors.toSet());
        if (unqualified.isEmpty()) {
            return false;
        }
        // The same duration can be documented as both a recurring interval and a one-time deadline.
        sources.stream().flatMap(NumericEvidence::nonRecurringQuantities).forEach(unqualified::remove);
        return !unqualified.isEmpty();
    }

    private static boolean reversesRelativeTiming(String draft, List<String> sources) {
        Set<RelativeTiming> reference = sources.stream().flatMap(NumericEvidence::relativeTimings)
                .collect(Collectors.toSet());
        return relativeTimings(draft).anyMatch(timing -> !reference.contains(timing)
                && reference.contains(new RelativeTiming(timing.duration(), !timing.before())));
    }

    private static Stream<RelativeTiming> relativeTimings(String text) {
        return RELATIVE_TIMING.matcher(compact(text)).results().map(match ->
                new RelativeTiming(match.group(1) + match.group(2), !match.group(3).endsWith("后")));
    }

    private enum Relation { BELOW, AT_MOST, EQUAL, AT_LEAST, ABOVE }
    private record RateThreshold(String rate, Relation relation, String duration) {}
    private record RelativeTiming(String duration, boolean before) {}
}
