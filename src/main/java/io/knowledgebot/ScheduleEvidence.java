package io.knowledgebot;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

final class ScheduleEvidence {
    private static final String CLOCK = "(?<![0-9.:])((?:[01]?[0-9]|2[0-3]):[0-5][0-9]|24:00)(?![0-9.:])";
    private static final Pattern CLOCK_TIME = Pattern.compile(CLOCK);
    private static final Pattern WINDOW = Pattern.compile(
            CLOCK + "\\h*(?:开始\\h*)?,?\\h*(?:[-–—~〜]|至|到)\\h*(?:(次日|翌日)\\h*)?" + CLOCK);
    private static final Pattern DEADLINE = Pattern.compile(CLOCK + "\\s*(之前|以前|之后|以后|前|后)");
    private static final Pattern SENTENCE_END = Pattern.compile("[。.!?！？;；\\r\\n]+");
    private static final String DAY = "[一二三四五六日天]";
    private static final String WEEK = "(?:周|星期|礼拜)";
    private static final Pattern WEEKDAY_GROUP = Pattern.compile(
            WEEK + DAY + "(?:\\s*(?:[、,/和及与或]\\s*(?:" + WEEK + ")?|" + WEEK + ")" + DAY + ")*");
    private static final Pattern WEEKDAY = Pattern.compile(DAY);
    private static final Pattern CALENDAR_CLOCK = Pattern.compile(
            "(?<![0-9个])((?:每个|每)?工作日|非工作日|周末|双休日|每(?:一)?天|每日|(?:法定)?节假日)"
            + "\\h*(?:的\\h*)?(?:北京时间\\h*)?" + CLOCK);

    private ScheduleEvidence() {}

    static String normalizeClockTimes(String text) {
        return CLOCK_TIME.matcher(text).replaceAll(match -> match.group().length() == 4 ? "0" + match.group() : match.group());
    }

    static boolean conflicts(String answer, List<String> excerpts) {
        var claimedWindows = windows(answer);
        if (!claimedWindows.isEmpty()) {
            var documented = new HashMap<TimeRange, Set<String>>();
            for (String excerpt : excerpts) {
                for (Window window : windows(excerpt)) {
                    documented.computeIfAbsent(window.time(), key -> new LinkedHashSet<>()).addAll(window.days());
                }
            }
            if (claimedWindows.stream().anyMatch(window -> !documented.containsKey(window.time())
                    || !documented.get(window.time()).containsAll(window.days()))) {
                return true;
            }
        }
        var claimedDays = WEEKDAY_GROUP.matcher(answer).results().flatMap(match -> weekdays(match.group())).toList();
        if (!claimedDays.isEmpty()) {
            var days = excerpts.stream().flatMap(text -> WEEKDAY_GROUP.matcher(text).results())
                    .flatMap(match -> weekdays(match.group())).collect(Collectors.toSet());
            if (!days.containsAll(claimedDays)) {
                return true;
            }
        }
        var claimedTimes = calendarTimes(answer).toList();
        if (!claimedTimes.isEmpty() && !excerpts.stream().flatMap(ScheduleEvidence::calendarTimes)
                .collect(Collectors.toSet()).containsAll(claimedTimes)) {
            return true;
        }
        var claimedDeadlines = deadlines(answer).toList();
        return !claimedDeadlines.isEmpty()
                && !excerpts.stream().flatMap(ScheduleEvidence::deadlines).collect(Collectors.toSet()).containsAll(claimedDeadlines);
    }

    private static List<Window> windows(String text) {
        var result = new ArrayList<Window>();
        for (String sentence : SENTENCE_END.split(text)) {
            var clocks = WINDOW.matcher(sentence);
            int from = 0;
            while (clocks.find()) {
                var dayGroups = WEEKDAY_GROUP.matcher(sentence).region(from, clocks.start());
                String group = "";
                while (dayGroups.find()) {
                    group = dayGroups.group();
                }
                String start = clocks.group(1);
                String end = clocks.group(3);
                boolean nextDay = clocks.group(2) != null || end.compareTo(start) < 0;
                result.add(new Window(new TimeRange(start, end, nextDay), weekdays(group).collect(Collectors.toSet())));
                from = clocks.end();
            }
        }
        return result;
    }

    private static Stream<String> weekdays(String group) {
        return WEEKDAY.matcher(group).results().map(match -> match.group().equals("天") ? "日" : match.group());
    }

    private static Stream<Deadline> deadlines(String text) {
        return DEADLINE.matcher(text).results().map(match -> new Deadline(match.group(1), match.group(2).endsWith("前")));
    }

    private static Stream<CalendarTime> calendarTimes(String text) {
        return CALENDAR_CLOCK.matcher(text).results().map(match -> new CalendarTime(calendar(match.group(1)), match.group(2)));
    }

    private static String calendar(String label) {
        return switch (label) {
            case "每个工作日", "每工作日" -> "工作日";
            case "每一天", "每日" -> "每天";
            case "双休日" -> "周末";
            default -> label;
        };
    }

    private record TimeRange(String start, String end, boolean nextDay) {}
    private record Window(TimeRange time, Set<String> days) {}
    private record Deadline(String time, boolean before) {}
    private record CalendarTime(String dayType, String time) {}
}
