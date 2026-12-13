package io.knowledgebot;

import java.math.BigDecimal;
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
    private static final String COUNT_UNIT = "(?:次|项|份|条|台|人|名|件|笔|页|步)";
    private static final String DATA_UNIT = "比特(?:/秒)?";
    private static final String RATE = "[+-]?" + DECIMAL + "[%‰]";
    private static final String THRESHOLD_VALUE = "(?:" + RATE + "|" + DECIMAL + "\\s*(?:" + COUNT_UNIT + "|" + DATA_UNIT + "))";
    private static final String CONDITIONAL_EQUALITY = "(?:为|是)(?=\\s*" + THRESHOLD_VALUE + "\\s*(?:时|则|的?情况下))";
    private static final String HAN_DIGITS = "零一二三四五六七八九";
    private static final String HAN_NONZERO = "[一二两三四五六七八九]";
    private static final String HAN_TENS = HAN_NONZERO + "十" + HAN_NONZERO + "?";
    private static final String HAN_HUNDREDS = HAN_NONZERO + "百(?:" + HAN_TENS + "|[零〇]" + HAN_NONZERO + ")?";
    private static final String HAN_THOUSANDS = HAN_NONZERO + "千(?:" + HAN_HUNDREDS
            + "|[零〇](?:" + HAN_TENS + "|" + HAN_NONZERO + "))?";
    private static final String HAN_NUMBER = "(?:" + HAN_THOUSANDS + "|" + HAN_HUNDREDS + "|"
            + HAN_NONZERO + "?十" + HAN_NONZERO + "?|" + HAN_NONZERO + "|[零〇])(?:点[" + HAN_DIGITS + "〇]+)?";
    private static final String HAN_NUMBER_CHARACTERS = HAN_DIGITS + "〇两十百千万亿点";
    private static final String RANGE_NUMBER = "(?:" + DECIMAL + "|" + HAN_NUMBER + ")";
    private static final String RANGE_SEPARATOR = "[-–—~〜至到]";
    private static final String RANGE_UNIT = "(?:(?:个\\h*)?" + TIME_UNIT + "|" + COUNT_UNIT + "|" + DATA_UNIT + "|[%‰])";
    private static final String DATA_START = "(?<![A-Za-z0-9_.第" + HAN_NUMBER_CHARACTERS + "])(?<![0-9]:)";
    private static final String DATA_SYMBOL = "(?:(?:[kKMGTPE]i?)?(?:B|bit|b)|字节|比特)";
    private static final String DATA_RATE_SUFFIX = "\\h*(?:/\\h*(?:s|秒)|ps)";
    private static final String DATA_END = "(?![A-Za-z0-9_币]|\\h*/)";
    private static final String SUSTAINED = "(?:连续|持续|维持|保持)\\s*("
            + DECIMAL + "\\s*(?:个\\s*)?" + TIME_UNIT + ")";
    private static final Pattern HAN_QUANTITY = Pattern.compile(
            "(?<![0-9第" + HAN_NUMBER_CHARACTERS + "])(" + HAN_NUMBER + ")"
            + "(?=\\s*(?:(?:个\\s*)?" + TIME_UNIT + "|" + COUNT_UNIT + "))");
    private static final Pattern SPOKEN_RATE = Pattern.compile(
            "([百千])分之\\s*(" + HAN_NUMBER + "|" + DECIMAL + ")(?![0-9" + HAN_NUMBER_CHARACTERS + "%‰]|\\.[0-9])");
    private static final Pattern NUMBER = Pattern.compile("[0-9]+(?:[.:][0-9]+)*(?:[%‰])?");
    private static final Pattern TIME_QUANTITY = Pattern.compile(
            "(?<![0-9.:])(" + DECIMAL + ")\\s*(?:个\\s*)?(" + TIME_UNIT + ")");
    private static final Pattern COUNT_QUANTITY = Pattern.compile(
            "(?<![0-9.:第])(" + DECIMAL + ")\\s*(" + COUNT_UNIT + ")");
    private static final Pattern RECURRING_INTERVAL = Pattern.compile(
            "(?:每(?:隔)?|间隔(?:为|是)?)\\s*:?\\s*(" + DECIMAL + ")\\s*(?:个\\s*)?(" + TIME_UNIT + ")");
    private static final Pattern RELATIVE_TIMING = Pattern.compile(
            "(" + DECIMAL + ")(?:个)?(" + TIME_UNIT + ")(以内|以前|之前|以后|之后|内|前|后)");
    private static final Pattern THRESHOLD = Pattern.compile(
            "(?:" + SUSTAINED + "\\s*(?:(?:且|并且?)\\s*)?)?"
            + "(?:(不超过|未超过|不得超过|不高于|不大于|至多|最多|小于等于|不低于|不小于|不少于|至少|大于等于|"
            + "未达到|达到|超过|高于|大于|低于|小于|少于|不足|等于|" + CONDITIONAL_EQUALITY + "|>=|<=|[><≥≤=])"
            + "\\s*(?:(?:重试|尝试|保留|收录|上传)\\s*)?(" + THRESHOLD_VALUE + ")"
            + "|(?<![0-9.])(" + THRESHOLD_VALUE + ")\\s*(及以上|或以上|及以下|或以下|以上|以下|以内))"
            + "(?:\\s*(?:(?:且|并且?)\\s*)?" + SUSTAINED + ")?");
    private static final Pattern GROUPING_COMMA = Pattern.compile("(?<=[0-9]),(?=[0-9]{3}(?:[^0-9]|$))");
    private static final Pattern NUMERIC_SEPARATOR = Pattern.compile("(?<=[0-9])\\h*([:.])\\h*(?=[0-9])");
    private static final Pattern RATE_SPACE = Pattern.compile("(?<=[0-9])\\h+([%‰])");
    private static final Pattern SPACES = Pattern.compile("\\s+");
    private static final Pattern DATA_MEASURE = Pattern.compile(DATA_START + "(?:(每秒)\\h*)?(" + RANGE_NUMBER + ")\\h*("
            + DATA_SYMBOL + ")(" + DATA_RATE_SUFFIX + ")?" + DATA_END);
    private static final Pattern DATA_SHARED_RANGE = Pattern.compile(DATA_START + "(?:(每秒)\\h*)?(" + RANGE_NUMBER + ")\\h*"
            + RANGE_SEPARATOR + "\\h*(" + RANGE_NUMBER + ")\\h*(" + DATA_SYMBOL + "(?:" + DATA_RATE_SUFFIX + ")?)" + DATA_END);
    private static final Pattern DATA_QUANTITY = Pattern.compile("(" + DECIMAL + ")(" + DATA_UNIT + ")");
    private static final Pattern QUANTITY_RANGE = Pattern.compile("(?<![0-9.:+第" + HAN_NUMBER_CHARACTERS + "-])"
            + "(" + RANGE_NUMBER + ")\\h*(" + RANGE_UNIT + ")?\\h*" + RANGE_SEPARATOR + "\\h*"
            + "(" + RANGE_NUMBER + ")\\h*(" + RANGE_UNIT + ")");

    private NumericEvidence() {}

    static boolean conflicts(String answer, List<String> excerpts) {
        String draft = normalize(answer);
        var sources = excerpts.stream().map(NumericEvidence::normalize).toList();
        return unsupported(draft, sources, text -> NUMBER.matcher(text).results().map(MatchResult::group))
                || unsupported(draft, sources, text -> QUANTITY_RANGE.matcher(text).results().map(MatchResult::group))
                || unsupported(draft, sources, text -> DATA_QUANTITY.matcher(text).results().map(MatchResult::group))
                || unsupported(draft, sources, NumericEvidence::timeQuantities)
                || unsupported(draft, sources, NumericEvidence::countQuantities)
                || unsupported(draft, sources, NumericEvidence::thresholds)
                || unsupported(draft, sources, text -> readTimeQuantities(RECURRING_INTERVAL, text))
                || dropsRecurringInterval(draft, sources)
                || reversesRelativeTiming(draft, sources)
                || ScheduleEvidence.conflicts(draft, sources);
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

    private static Stream<String> countQuantities(String text) {
        return COUNT_QUANTITY.matcher(text).results()
                .map(match -> countUnit(match.group(1) + match.group(2)));
    }

    private static String countUnit(String amount) {
        return amount.endsWith("名") ? amount.substring(0, amount.length() - 1) + "人" : amount;
    }

    private static Stream<String> nonRecurringQuantities(String text) {
        var recurring = RECURRING_INTERVAL.matcher(text).results().map(match -> match.start(1)).collect(Collectors.toSet());
        return TIME_QUANTITY.matcher(text).results()
                .filter(match -> !recurring.contains(match.start(1))).map(NumericEvidence::timeQuantity);
    }

    private static Stream<Threshold> thresholds(String text) {
        return THRESHOLD.matcher(text).results().map(match -> {
            String leadingRelation = match.group(2);
            String duration = match.group(1) != null ? match.group(1) : match.group(6);
            String value = leadingRelation == null ? match.group(4) : match.group(3);
            Relation relation = relation(leadingRelation == null ? match.group(5) : leadingRelation);
            return new Threshold(countUnit(compact(value)), relation, duration == null ? ""
                    : compact(duration).replace("个", "").replace("秒钟", "秒"));
        });
    }

    private static Relation relation(String wording) {
        return switch (wording) {
            case "不超过", "未超过", "不得超过", "不高于", "不大于", "至多", "最多", "小于等于", "<=", "≤",
                    "以下", "及以下", "或以下", "以内" -> Relation.AT_MOST;
            case "不低于", "不小于", "不少于", "至少", "大于等于", "达到", ">=", "≥",
                    "以上", "及以上", "或以上" -> Relation.AT_LEAST;
            case "未达到", "低于", "小于", "少于", "不足", "<" -> Relation.BELOW;
            case "超过", "高于", "大于", ">" -> Relation.ABOVE;
            case "等于", "=", "为", "是" -> Relation.EQUAL;
            default -> throw new IllegalArgumentException("Unrecognized comparison");
        };
    }

    private static String normalize(String text) {
        String normalized = Normalizer.normalize(text, Normalizer.Form.NFKC);
        normalized = TextSearch.keepContextCodes(normalized, Set.of());
        normalized = SPOKEN_RATE.matcher(normalized).replaceAll(match -> {
            String value = match.group(2);
            if (!Character.isDigit(value.charAt(0))) {
                value = hanNumber(value);
            }
            return value + (match.group(1).equals("百") ? "%" : "‰");
        });
        normalized = HAN_QUANTITY.matcher(normalized).replaceAll(match -> hanNumber(match.group(1)));
        normalized = GROUPING_COMMA.matcher(normalized).replaceAll("");
        normalized = NUMERIC_SEPARATOR.matcher(normalized).replaceAll("$1");
        normalized = RATE_SPACE.matcher(normalized).replaceAll("$1");
        normalized = DATA_SHARED_RANGE.matcher(normalized).replaceAll(NumericEvidence::expandDataRange);
        normalized = DATA_MEASURE.matcher(normalized).replaceAll(NumericEvidence::normalizeDataMeasure);
        normalized = QUANTITY_RANGE.matcher(normalized).replaceAll(NumericEvidence::normalizeRange);
        return ScheduleEvidence.normalizeClockTimes(normalized);
    }

    private static String normalizeRange(MatchResult match) {
        String endUnit = match.group(4);
        String startUnit = match.group(2) == null ? endUnit : match.group(2);
        return endpoint(match.group(1), startUnit) + "至" + endpoint(match.group(3), endUnit);
    }

    private static String expandDataRange(MatchResult match) {
        String prefix = match.group(1) == null ? "" : match.group(1);
        String unit = match.group(4);
        return prefix + match.group(2) + unit + "至" + prefix + match.group(3) + unit;
    }

    private static String normalizeDataMeasure(MatchResult match) {
        String symbol = match.group(3);
        int exponent = switch (symbol.charAt(0)) {
            case 'k', 'K' -> 1;
            case 'M' -> 2;
            case 'G' -> 3;
            case 'T' -> 4;
            case 'P' -> 5;
            case 'E' -> 6;
            default -> 0;
        };
        boolean binary = exponent != 0 && symbol.charAt(1) == 'i';
        boolean bytes = symbol.endsWith("B") || symbol.equals("字节");
        var factor = BigDecimal.valueOf(binary ? 1024 : 1000).pow(exponent);
        String number = match.group(2);
        var amount = new BigDecimal(Character.isDigit(number.charAt(0)) ? number : hanNumber(number));
        var bits = amount.multiply(factor).multiply(BigDecimal.valueOf(bytes ? 8 : 1));
        boolean perSecond = match.group(1) != null || match.group(4) != null;
        return bits.stripTrailingZeros().toPlainString() + (perSecond ? "比特/秒" : "比特");
    }

    private static String endpoint(String value, String unit) {
        String amount = Character.isDigit(value.charAt(0)) ? value : hanNumber(value);
        return amount + countUnit(compact(unit).replace("个", "").replace("秒钟", "秒"));
    }

    private static String hanNumber(String number) {
        int point = number.indexOf('点');
        int end = point < 0 ? number.length() : point;
        int integer = 0;
        int digit = 0;
        for (int index = 0; index < end; index++) {
            char character = number.charAt(index);
            int place = switch (character) {
                case '十' -> 10;
                case '百' -> 100;
                case '千' -> 1000;
                default -> 0;
            };
            if (place == 0) {
                digit = hanDigit(character);
            } else {
                integer += (index == 0 ? 1 : digit) * place;
                digit = 0;
            }
        }
        StringBuilder decimal = new StringBuilder().append(integer + digit);
        if (point >= 0) {
            decimal.append('.');
            for (int index = point + 1; index < number.length(); index++) {
                decimal.append(hanDigit(number.charAt(index)));
            }
        }
        return decimal.toString();
    }

    private static int hanDigit(char digit) {
        return switch (digit) {
            case '〇' -> 0;
            case '两' -> 2;
            default -> HAN_DIGITS.indexOf(digit);
        };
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
                new RelativeTiming(timeQuantity(match), !match.group(3).endsWith("后")));
    }

    private enum Relation { BELOW, AT_MOST, EQUAL, AT_LEAST, ABOVE }
    private record Threshold(String amount, Relation relation, String duration) {}
    private record RelativeTiming(String duration, boolean before) {}
}
