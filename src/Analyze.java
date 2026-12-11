import java.io.Console;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.*;
import java.time.format.TextStyle;
import java.util.*;
import java.util.stream.Stream;

/**
 * Reads the outage logs written by Main and prints a summary.
 *
 * Usage: wifireport [period] [log folder]   (see USAGE below; the README explains installing it)
 *    or: java Analyze.java [period] [log folder]   (no install, but recompiles on every run)
 *
 * Outages where the Pi itself lost Wi-Fi (a WIFI-DISCONNECTED or NOTE line) are not real
 * internet outages, so they are listed separately and left out of the statistics.
 */
public class Analyze {

    static final ZoneId ZONE = ZoneId.of("America/Edmonton");

    static final String USAGE = """
            Usage: wifireport [period] [log folder]

            With no options in a terminal, wifireport shows a menu to pick the period from.

            Period (default: all time):
              --all                  every outage in the logs
              --last N               the last N days, including today (e.g. --last 14, --last 30)
              --from YYYY-MM-DD      from the start of this date...
              --to YYYY-MM-DD        ...to the end of this date (default: today)

            The log folder defaults to ~/outages. Dates are local time (America/Edmonton).
            """;

    record Outage(OffsetDateTime start, OffsetDateTime end, boolean piProblem) {
        Duration duration() { return Duration.between(start, end); }
        ZonedDateTime localStart() { return start.atZoneSameInstant(ZONE); }
    }

    // What to report on. from and to are null for all time; otherwise both are inclusive dates.
    record Request(Path dir, LocalDate from, LocalDate to, String label) {}

    public static void main(String[] args) throws IOException {
        if (Arrays.asList(args).contains("-h") || Arrays.asList(args).contains("--help")) {
            System.out.print(USAGE);
            return;
        }
        Request req;
        try {
            req = parseArgs(args);
        } catch (IllegalArgumentException e) {
            System.err.println("wifireport: " + e.getMessage() + "\n");
            System.err.print(USAGE);
            System.exit(2);
            return;
        }

        // A person at a terminal with no options gets the menu. Scripts, pipes and
        // `ssh host wifireport` (no terminal) still get the all-time report as before.
        Console con = System.console();
        if (args.length == 0 && con != null) menu(con, req.dir());
        else report(req);
    }

    static final String MENU = """

            Wi-Fi outage report
              1) All time
              2) Last 14 days
              3) Last 30 days
              4) Custom dates
              q) Quit
            """;

    static void menu(Console con, Path dir) throws IOException {
        while (true) {
            System.out.print(MENU);
            String choice = ask(con, "Choose 1-4, or q to quit: ");
            if (choice == null) return; // Ctrl+D
            Request req;
            switch (choice.trim().toLowerCase()) {
                case "1" -> req = new Request(dir, null, null, null);
                case "2" -> req = lastDays(dir, 14);
                case "3" -> req = lastDays(dir, 30);
                case "4" -> {
                    req = askDates(con, dir);
                    if (req == null) continue; // went back to the menu
                }
                case "q", "quit", "exit" -> { return; }
                default -> {
                    System.out.println("Please type 1, 2, 3, 4 or q.");
                    continue;
                }
            }
            System.out.println();
            report(req);
            String next = ask(con, "\nPress Enter for the menu, or q to quit: ");
            if (next == null || next.trim().equalsIgnoreCase("q")) return;
        }
    }

    // Asks for a custom window. Returns null to go back to the menu.
    static Request askDates(Console con, Path dir) {
        LocalDate today = LocalDate.now(ZONE);
        while (true) {
            LocalDate from = askDate(con, "From (YYYY-MM-DD, or Enter to go back): ", null);
            if (from == null) return null;
            if (from.isAfter(today)) {
                System.out.println(from + " is in the future.");
                continue;
            }
            LocalDate to = askDate(con, "To (YYYY-MM-DD, or Enter for today): ", today);
            if (to == null) return null;
            if (to.isBefore(from)) {
                System.out.println("The end date " + to + " is before the start date " + from + ".");
                continue;
            }
            return new Request(dir, from, to, null);
        }
    }

    // Asks until it gets a date. Enter alone gives blank; Ctrl+D gives null.
    static LocalDate askDate(Console con, String prompt, LocalDate blank) {
        while (true) {
            String s = ask(con, prompt);
            if (s == null) return null;
            if (s.isBlank()) return blank;
            try {
                return LocalDate.parse(s.trim());
            } catch (DateTimeException e) {
                System.out.println("Please type a date like 2026-12-01.");
            }
        }
    }

    // Prints the prompt (taken literally, not as a format) and reads a line; null on Ctrl+D.
    static String ask(Console con, String prompt) {
        System.out.flush();
        return con.readLine("%s", prompt);
    }

    static Request lastDays(Path dir, int n) {
        LocalDate today = LocalDate.now(ZONE);
        return new Request(dir, today.minusDays(n - 1), today, "last " + n + (n == 1 ? " day" : " days"));
    }

    static void report(Request req) throws IOException {
        Path dir = req.dir();
        List<Path> files = logFiles(dir);
        if (files.isEmpty()) {
            System.out.println("No outage logs found in " + dir);
            return;
        }

        List<Outage> all = parse(files);
        System.out.println("Outage report for " + dir + " (" + files.size() + " log file(s))");

        // For a time window: the part of the window the logs cover, from the start of the day
        // of the first logged outage (when monitoring is known to have been running) up to now.
        OffsetDateTime periodStart = null, periodEnd = null;
        if (req.from() != null) {
            OffsetDateTime from = req.from().atStartOfDay(ZONE).toOffsetDateTime();
            OffsetDateTime to = req.to().plusDays(1).atStartOfDay(ZONE).toOffsetDateTime();
            OffsetDateTime dataStart = all.isEmpty() ? from
                    : all.get(0).localStart().toLocalDate().atStartOfDay(ZONE).toOffsetDateTime();
            periodStart = later(from, dataStart);
            periodEnd = earlier(to, OffsetDateTime.now(ZONE));

            System.out.println("Period: " + req.from() + " to " + req.to()
                    + (req.label() != null ? " (" + req.label() + ")" : ""));
            if (!periodStart.isBefore(periodEnd)) {
                System.out.println("\nNo log data in this period"
                        + (all.isEmpty() ? "." : ": the logs start on " + dataStart.toLocalDate() + "."));
                return;
            }
            if (periodStart.isAfter(from))
                System.out.println("Note: the logs start on " + dataStart.toLocalDate() + ", so the period is counted from then.");
            System.out.println("Outages that cross the edge of the period count only the part inside it.");

            OffsetDateTime s = periodStart, e = periodEnd;
            all = all.stream()
                    .filter(o -> o.end().isAfter(s) && o.start().isBefore(e))
                    .map(o -> new Outage(later(o.start(), s), earlier(o.end(), e), o.piProblem()))
                    .toList();
        }

        List<Outage> real = all.stream().filter(o -> !o.piProblem()).toList();
        List<Outage> pi = all.stream().filter(Outage::piProblem).toList();

        if (real.isEmpty()) {
            System.out.println("\nNo internet outages recorded" + (req.from() != null ? " in this period." : "."));
        } else {
            OffsetDateTime first = real.get(0).start();
            OffsetDateTime last = real.get(real.size() - 1).end();
            Duration period;
            if (req.from() == null) {
                System.out.println("Covering " + first.toLocalDate() + " to " + last.toLocalDate());
                period = Duration.ofDays(Math.max(1, Duration.between(first, last).toDays() + 1));
            } else {
                period = Duration.between(periodStart, periodEnd);
            }

            section("Overall");
            summary(real, period);

            section("By month");
            Map<YearMonth, List<Outage>> byMonth = new TreeMap<>();
            for (Outage o : real) byMonth.computeIfAbsent(YearMonth.from(o.localStart()), k -> new ArrayList<>()).add(o);
            System.out.printf("%-8s %7s %10s %10s %10s%n", "month", "count", "total", "average", "longest");
            for (var e : byMonth.entrySet()) {
                List<Outage> m = e.getValue();
                System.out.printf("%-8s %7d %10s %10s %10s%n", e.getKey(), m.size(),
                        fmt(total(m)), fmt(total(m).dividedBy(m.size())), fmt(longest(m).duration()));
            }

            section("By hour of day (outage start, local time)");
            int[] byHour = new int[24];
            for (Outage o : real) byHour[o.localStart().getHour()]++;
            for (int h = 0; h < 24; h++) bar(String.format("%02d:00", h), byHour[h], max(byHour));

            section("By day of week");
            int[] byDay = new int[7];
            for (Outage o : real) byDay[o.localStart().getDayOfWeek().getValue() - 1]++;
            for (DayOfWeek d : DayOfWeek.values())
                bar(d.getDisplayName(TextStyle.SHORT, Locale.ENGLISH), byDay[d.getValue() - 1], max(byDay));

            section("Outages per day");
            Map<LocalDate, Integer> perDay = new TreeMap<>();
            // All time: from the first outage to the last. A window: every day in it, up to today.
            LocalDate firstDay = req.from() == null ? real.get(0).localStart().toLocalDate()
                    : periodStart.atZoneSameInstant(ZONE).toLocalDate();
            LocalDate lastDay = req.from() == null ? real.get(real.size() - 1).localStart().toLocalDate()
                    : periodEnd.minusNanos(1).atZoneSameInstant(ZONE).toLocalDate();
            for (LocalDate d = firstDay; !d.isAfter(lastDay); d = d.plusDays(1)) perDay.put(d, 0);
            for (Outage o : real) perDay.merge(o.localStart().toLocalDate(), 1, Integer::sum);
            int maxPerDay = perDay.values().stream().max(Integer::compare).orElse(0);
            for (var e : perDay.entrySet()) bar(e.getKey().toString(), e.getValue(), maxPerDay);

            section("Longest outages");
            real.stream().sorted(Comparator.comparing(Outage::duration).reversed()).limit(5)
                    .forEach(o -> System.out.printf("%10s  starting %s%n", fmt(o.duration()), o.localStart().toLocalDateTime()));
        }

        if (!pi.isEmpty()) {
            section("Excluded: the Pi lost its own Wi-Fi");
            for (Outage o : pi)
                System.out.printf("%10s  starting %s%n", fmt(o.duration()), o.localStart().toLocalDateTime());
        }
    }

    // The monthly log files in a folder, oldest first. Also used by WifiDb.
    static List<Path> logFiles(Path dir) throws IOException {
        try (Stream<Path> s = Files.list(dir)) {
            return s.filter(p -> p.getFileName().toString().matches("outages-\\d{4}-\\d{2}\\.txt")).sorted().toList();
        }
    }

    // What the logs hold: the finished outages, plus the start of one still going
    // (a START with no UP yet), or null if there is none.
    record Logs(List<Outage> outages, OffsetDateTime ongoingStart, boolean ongoingPiProblem) {}

    // The report counts only finished outages, and notes one that is still going.
    static List<Outage> parse(List<Path> files) throws IOException {
        Logs logs = read(files);
        if (logs.ongoingStart() != null)
            System.out.println("Note: an outage starting " + logs.ongoingStart() + " is still in progress and is not counted.");
        return logs.outages();
    }

    // Reads every file in order. An outage that continues into the next month's file
    // (a CONTINUED line) is joined back into one outage. Also used by WifiDb.
    static Logs read(List<Path> files) throws IOException {
        List<Outage> outages = new ArrayList<>();
        OffsetDateTime start = null;
        boolean piProblem = false;
        for (Path f : files) {
            int n = 0;
            for (String line : Files.readAllLines(f)) {
                n++;
                String[] parts = line.trim().split(" ", 2);
                try {
                    switch (parts[0]) {
                        case "START" -> {
                            if (start != null) warn(f, n, "START without an UP for the previous outage; skipping it");
                            start = OffsetDateTime.parse(parts[1].trim());
                            piProblem = false;
                        }
                        case "WIFI-DISCONNECTED", "NOTE" -> piProblem = true;
                        case "UP" -> {
                            if (start == null) { warn(f, n, "UP without a START"); continue; }
                            outages.add(new Outage(start, OffsetDateTime.parse(parts[1].trim()), piProblem));
                            start = null;
                        }
                        default -> { } // status header, DOWN, CONTINUED, WIFI-RECONNECTED, totals
                    }
                } catch (DateTimeException e) {
                    warn(f, n, "unreadable timestamp: " + line);
                }
            }
        }
        return new Logs(outages, start, start != null && piProblem);
    }

    // period: the length of time the statistics cover, for outages per day and uptime.
    static void summary(List<Outage> list, Duration period) {
        Duration total = total(list);
        double days = period.toSeconds() / 86400.0;
        System.out.println("Outages:          " + list.size());
        System.out.println("Total downtime:   " + fmt(total));
        System.out.println("Average outage:   " + fmt(total.dividedBy(list.size())));
        System.out.println("Median outage:    " + fmt(list.stream().map(Outage::duration).sorted().toList().get(list.size() / 2)));
        System.out.println("Longest outage:   " + fmt(longest(list).duration()) + " (" + longest(list).localStart().toLocalDateTime() + ")");
        System.out.printf ("Outages per day:  %.1f%n", (double) list.size() / days);
        System.out.printf ("Uptime:           %.3f%%%n", 100.0 * (1 - (double) total.toSeconds() / period.toSeconds()));
    }

    static Request parseArgs(String[] args) {
        boolean all = false;
        Integer last = null;
        LocalDate from = null, to = null;
        String folder = null;
        for (int i = 0; i < args.length; i++) {
            String a = args[i];
            switch (a) {
                case "--all" -> all = true;
                case "--last" -> last = positiveInt(value(args, ++i, a), a);
                case "--from" -> from = date(value(args, ++i, a), a);
                case "--to" -> to = date(value(args, ++i, a), a);
                default -> {
                    if (a.startsWith("-")) throw new IllegalArgumentException("unknown option " + a);
                    if (folder != null) throw new IllegalArgumentException("more than one log folder given: " + folder + ", " + a);
                    folder = a;
                }
            }
        }
        if ((all ? 1 : 0) + (last != null ? 1 : 0) + (from != null || to != null ? 1 : 0) > 1)
            throw new IllegalArgumentException("choose only one of --all, --last, or --from/--to");
        if (to != null && from == null) throw new IllegalArgumentException("--to needs a --from date");

        Path dir = Path.of(folder != null ? folder : System.getProperty("user.home") + "/outages");
        LocalDate today = LocalDate.now(ZONE);
        if (last != null) return lastDays(dir, last);
        if (from != null) {
            if (to == null) to = today;
            if (from.isAfter(to)) throw new IllegalArgumentException("--from " + from + " is after --to " + to);
            if (from.isAfter(today)) throw new IllegalArgumentException("--from " + from + " is in the future");
            return new Request(dir, from, to, null);
        }
        return new Request(dir, null, null, null);
    }

    static String value(String[] args, int i, String option) {
        if (i >= args.length) throw new IllegalArgumentException(option + " needs a value");
        return args[i];
    }

    static int positiveInt(String s, String option) {
        try {
            int n = Integer.parseInt(s);
            if (n >= 1) return n;
        } catch (NumberFormatException ignored) { }
        throw new IllegalArgumentException(option + " needs a whole number of days (1 or more), not " + s);
    }

    static LocalDate date(String s, String option) {
        try {
            return LocalDate.parse(s);
        } catch (DateTimeException e) {
            throw new IllegalArgumentException(option + " needs a date like 2026-12-01, not " + s);
        }
    }

    static OffsetDateTime later(OffsetDateTime a, OffsetDateTime b) {
        return a.isAfter(b) ? a : b;
    }

    static OffsetDateTime earlier(OffsetDateTime a, OffsetDateTime b) {
        return a.isBefore(b) ? a : b;
    }

    static Duration total(List<Outage> list) {
        return list.stream().map(Outage::duration).reduce(Duration.ZERO, Duration::plus);
    }

    static Outage longest(List<Outage> list) {
        return list.stream().max(Comparator.comparing(Outage::duration)).orElseThrow();
    }

    static int max(int[] a) {
        return Arrays.stream(a).max().orElse(0);
    }

    static void bar(String label, int count, int max) {
        int width = max == 0 ? 0 : (int) Math.round(30.0 * count / max);
        System.out.printf("%-10s %4d %s%n", label, count, "#".repeat(width));
    }

    static void section(String title) {
        System.out.println("\n== " + title + " ==");
    }

    static void warn(Path f, int line, String msg) {
        System.err.println("Warning: " + f.getFileName() + " line " + line + ": " + msg);
    }

    static String fmt(Duration d) {
        long h = d.toHours();
        return (h > 0 ? h + "h" : "") + d.toMinutesPart() + "m" + d.toSecondsPart() + "s";
    }
}
