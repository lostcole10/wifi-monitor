import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
import java.time.DateTimeException;
import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Set;

/**
 * Builds a SQLite database from the outage logs written by Main, for dashboards and ad-hoc queries.
 *
 * Usage: wifidb [log folder] [database file]   (defaults: ~/outages and <log folder>/outages.db)
 *
 * The text logs stay the only record: every run rebuilds the database from scratch, so it
 * always matches the logs (hand edits included) and can be deleted at any time. It is built
 * in a temporary file and then moved into place, so a reader never sees a half-built database.
 *
 * Needs the SQLite JDBC driver on the classpath (Debian: libxerial-sqlite-jdbc-java).
 */
public class WifiDb {

    static final String USAGE = "Usage: wifidb [log folder] [database file]\n"
            + "Defaults: ~/outages and <log folder>/outages.db\n";

    static final String[] SCHEMA = {
            // One row per outage. Times are as written in the logs (ISO-8601, local time with offset),
            // plus Unix seconds for easy maths and sorting.
            """
            CREATE TABLE outages (
                id               INTEGER PRIMARY KEY,
                start_time       TEXT    NOT NULL,
                end_time         TEXT,              -- NULL while the outage is still going
                start_unix       INTEGER NOT NULL,
                end_unix         INTEGER,           -- NULL while the outage is still going
                duration_seconds INTEGER,           -- NULL while the outage is still going
                pi_problem       INTEGER NOT NULL   -- 1 if the Pi lost its own Wi-Fi (not a real internet outage)
            )""",
            "CREATE INDEX outages_start ON outages(start_unix)",

            // Every status line from the logs, in order.
            """
            CREATE TABLE events (
                id        INTEGER PRIMARY KEY,
                file      TEXT    NOT NULL,  -- log file name, e.g. outages-2026-12.txt
                line      INTEGER NOT NULL,  -- line number in that file
                type      TEXT    NOT NULL,  -- START, DOWN, UP, WIFI-DISCONNECTED, WIFI-RECONNECTED, CONTINUED or NOTE
                time      TEXT,              -- NULL for CONTINUED and NOTE lines, and unreadable timestamps
                time_unix INTEGER,
                text      TEXT    NOT NULL   -- the whole line
            )""",
            "CREATE INDEX events_time ON events(time_unix)",

            // One row describing this build, so a dashboard can show how fresh the data is.
            """
            CREATE TABLE build_info (
                built_at      TEXT    NOT NULL,
                built_at_unix INTEGER NOT NULL,
                log_folder    TEXT    NOT NULL,
                log_files     INTEGER NOT NULL,
                outages       INTEGER NOT NULL,
                events        INTEGER NOT NULL
            )""",
    };

    static final Set<String> EVENT_TYPES =
            Set.of("START", "DOWN", "UP", "WIFI-DISCONNECTED", "WIFI-RECONNECTED", "CONTINUED", "NOTE");

    public static void main(String[] args) throws IOException, SQLException {
        if (args.length > 2 || (args.length > 0 && args[0].startsWith("-"))) {
            System.err.print(USAGE);
            System.exit(args.length == 1 && (args[0].equals("-h") || args[0].equals("--help")) ? 0 : 2);
        }
        Path dir = Path.of(args.length > 0 ? args[0] : System.getProperty("user.home") + "/outages");
        Path db = args.length > 1 ? Path.of(args[1]) : dir.resolve("outages.db");
        Path tmp = db.resolveSibling(db.getFileName() + ".tmp");

        try {
            Class.forName("org.sqlite.JDBC");
        } catch (ClassNotFoundException e) {
            System.err.println("wifidb: the SQLite JDBC driver is not on the classpath. Install it with\n"
                    + "  sudo apt install libxerial-sqlite-jdbc-java\n"
                    + "and run wifidb with /usr/share/java/sqlite-jdbc.jar on the classpath (see the README).");
            System.exit(1);
        }

        List<Path> files = Analyze.logFiles(dir);
        Analyze.Logs logs = Analyze.read(files);

        Files.deleteIfExists(tmp);
        int outages, events;
        try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + tmp)) {
            c.setAutoCommit(false);
            try (Statement s = c.createStatement()) {
                for (String sql : SCHEMA) s.execute(sql);
            }
            outages = insertOutages(c, logs);
            events = insertEvents(c, files);
            OffsetDateTime now = OffsetDateTime.now(Analyze.ZONE).withNano(0);
            try (PreparedStatement p = c.prepareStatement("INSERT INTO build_info VALUES (?, ?, ?, ?, ?, ?)")) {
                p.setString(1, iso(now));
                p.setLong(2, now.toEpochSecond());
                p.setString(3, dir.toAbsolutePath().toString());
                p.setInt(4, files.size());
                p.setInt(5, outages);
                p.setInt(6, events);
                p.executeUpdate();
            }
            c.commit();
        } catch (SQLException | IOException | RuntimeException e) {
            Files.deleteIfExists(tmp);
            throw e;
        }
        Files.move(tmp, db, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        System.out.printf("Wrote %s: %d outages and %d events from %d log file(s)%n", db, outages, events, files.size());
    }

    static int insertOutages(Connection c, Analyze.Logs logs) throws SQLException {
        int count = 0;
        try (PreparedStatement p = c.prepareStatement(
                "INSERT INTO outages (start_time, end_time, start_unix, end_unix, duration_seconds, pi_problem) VALUES (?, ?, ?, ?, ?, ?)")) {
            for (Analyze.Outage o : logs.outages()) {
                p.setString(1, iso(o.start()));
                p.setString(2, iso(o.end()));
                p.setLong(3, o.start().toEpochSecond());
                p.setLong(4, o.end().toEpochSecond());
                p.setLong(5, o.duration().toSeconds());
                p.setInt(6, o.piProblem() ? 1 : 0);
                p.addBatch();
                count++;
            }
            if (logs.ongoingStart() != null) {
                p.setString(1, iso(logs.ongoingStart()));
                p.setNull(2, Types.VARCHAR);
                p.setLong(3, logs.ongoingStart().toEpochSecond());
                p.setNull(4, Types.INTEGER);
                p.setNull(5, Types.INTEGER);
                p.setInt(6, logs.ongoingPiProblem() ? 1 : 0);
                p.addBatch();
                count++;
            }
            p.executeBatch();
        }
        return count;
    }

    static int insertEvents(Connection c, List<Path> files) throws SQLException, IOException {
        int count = 0;
        try (PreparedStatement p = c.prepareStatement(
                "INSERT INTO events (file, line, type, time, time_unix, text) VALUES (?, ?, ?, ?, ?, ?)")) {
            for (Path f : files) {
                int n = 0;
                for (String line : Files.readAllLines(f)) {
                    n++;
                    String text = line.trim();
                    String[] parts = text.split(" ", 2);
                    if (!EVENT_TYPES.contains(parts[0])) continue; // header, totals, blank lines

                    OffsetDateTime time = null;
                    if (parts.length > 1 && !parts[0].equals("CONTINUED") && !parts[0].equals("NOTE")) {
                        try {
                            time = OffsetDateTime.parse(parts[1].trim());
                        } catch (DateTimeException e) {
                            // Kept with no time; Analyze.read has already warned about it.
                        }
                    }
                    p.setString(1, f.getFileName().toString());
                    p.setInt(2, n);
                    p.setString(3, parts[0]);
                    p.setString(4, iso(time));
                    if (time == null) p.setNull(5, Types.INTEGER); else p.setLong(5, time.toEpochSecond());
                    p.setString(6, text);
                    p.addBatch();
                    count++;
                }
            }
            p.executeBatch();
        }
        return count;
    }

    static String iso(OffsetDateTime t) {
        return t == null ? null : DateTimeFormatter.ISO_OFFSET_DATE_TIME.format(t);
    }
}
