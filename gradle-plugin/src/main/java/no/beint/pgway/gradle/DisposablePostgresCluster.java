package no.beint.pgway.gradle;

import java.io.IOException;
import java.io.PrintWriter;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.time.Duration;
import java.util.Comparator;
import java.util.List;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.Logger;
import javax.sql.DataSource;
import org.postgresql.Driver;

/** Disposable, loopback-only PostgreSQL 19+ cluster for build-time migration verification. */
final class DisposablePostgresCluster implements AutoCloseable {
    private static final Driver DRIVER = new Driver();

    private final Path directory;
    private final Path binDir;
    private final String password;
    private final Thread shutdownHook;
    private boolean shutdownHookRegistered;
    private int port;
    private boolean started;
    private boolean closed;
    private int nextDatabaseId = 1;
    private boolean defaultDatabaseClaimed;

    DisposablePostgresCluster(String configuredBin) throws IOException, InterruptedException {
        this.binDir = discoverPostgresBin(configuredBin);
        this.directory = Files.createTempDirectory("pgway-verify-pg-");
        this.password = UUID.randomUUID().toString();
        this.shutdownHook = new Thread(() -> {
            try {
                close();
            } catch (IOException _) {
                // Best-effort cleanup during JVM shutdown.
            }
        }, "pgway-verify-pg-cleanup");
        try {
            Runtime.getRuntime().addShutdownHook(shutdownHook);
            shutdownHookRegistered = true;
            String version = run(Duration.ofSeconds(10), "postgres", "--version");
            if (!version.matches("(?s).*PostgreSQL\\) (19|[2-9][0-9])\\..*")) {
                throw new IOException("Pgway requires PostgreSQL 19+ binaries for build verification, found: " + version.strip());
            }
            Path pwFile = directory.resolve("pw");
            Files.writeString(pwFile, password);
            try {
                run(
                    Duration.ofSeconds(60),
                    "initdb",
                    "-D",
                    dataDir().toString(),
                    "--username=pgway",
                    "--auth=scram-sha-256",
                    "--pwfile=" + pwFile,
                    "--encoding=UTF8",
                    "--locale=C",
                    "--no-sync"
                );
            } finally {
                Files.deleteIfExists(pwFile);
            }
            startPostmaster();
        } catch (IOException | InterruptedException | RuntimeException e) {
            try {
                close();
            } catch (Exception suppressed) {
                e.addSuppressed(suppressed);
            }
            throw e;
        }
    }

    String url(String database) {
        return "jdbc:postgresql://127.0.0.1:" + port + "/" + database;
    }

    String user() {
        return "pgway";
    }

    String password() {
        return password;
    }

    DataSource dataSource() {
        return dataSource("postgres");
    }

    DataSource dataSource(String database) {
        String jdbcUrl = url(database);
        return new DataSource() {
            private PrintWriter logWriter;
            private int loginTimeout;

            @Override
            public Connection getConnection() throws SQLException {
                return getConnection(user(), password());
            }

            @Override
            public Connection getConnection(String username, String pwd) throws SQLException {
                Properties props = new Properties();
                props.setProperty("user", username);
                props.setProperty("password", pwd);
                Connection conn = DRIVER.connect(jdbcUrl, props);
                if (conn == null) {
                    throw new SQLException("PostgreSQL driver rejected URL: " + jdbcUrl);
                }
                return conn;
            }

            @Override
            public PrintWriter getLogWriter() {
                return logWriter;
            }

            @Override
            public void setLogWriter(PrintWriter out) {
                this.logWriter = out;
            }

            @Override
            public void setLoginTimeout(int seconds) {
                this.loginTimeout = seconds;
            }

            @Override
            public int getLoginTimeout() {
                return loginTimeout;
            }

            @Override
            public Logger getParentLogger() throws SQLFeatureNotSupportedException {
                throw new SQLFeatureNotSupportedException();
            }

            @Override
            public <T> T unwrap(Class<T> iface) throws SQLException {
                if (iface.isInstance(this)) {
                    return iface.cast(this);
                }
                throw new SQLException("Not a wrapper for " + iface.getName());
            }

            @Override
            public boolean isWrapperFor(Class<?> iface) {
                return iface.isInstance(this);
            }
        };
    }

    synchronized void createDatabase(String database) throws SQLException {
        if (closed) {
            throw new IllegalStateException("Disposable PostgreSQL cluster is closed");
        }
        try (Connection c = dataSource("postgres").getConnection(); var s = c.createStatement()) {
            s.execute("CREATE DATABASE \"" + database.replace("\"", "\"\"") + "\"");
        }
    }

    /**
     * Returns the name of a fresh, empty database on this cluster. The first caller receives the
     * freshly initialized {@code postgres} database with zero creation overhead; subsequent callers
     * get newly created isolated databases (serialized because PostgreSQL locks {@code template1}
     * during {@code CREATE DATABASE}).
     */
    synchronized String allocateFreshDatabase() throws SQLException {
        if (closed) {
            throw new IllegalStateException("Disposable PostgreSQL cluster is closed");
        }
        if (!defaultDatabaseClaimed) {
            defaultDatabaseClaimed = true;
            return "postgres";
        }
        String database = "pgway_verify_" + (++nextDatabaseId);
        createDatabase(database);
        return database;
    }

    private Path dataDir() {
        return directory.resolve("data");
    }

    private void startPostmaster() throws IOException, InterruptedException {
        IOException lastFailure = null;
        for (int attempt = 1; attempt <= 3; attempt++) {
            try (ServerSocket socket = new ServerSocket(0, 0, InetAddress.getLoopbackAddress())) {
                port = socket.getLocalPort();
            }
            try {
                run(
                    Duration.ofSeconds(60),
                    "pg_ctl",
                    "-D",
                    dataDir().toString(),
                    "-l",
                    directory.resolve("postgres.log").toString(),
                    "-o",
                    "-h 127.0.0.1 -p " + port
                        + " -c unix_socket_directories=''"
                        + " -c max_connections=100"
                        + " -c shared_buffers=16MB"
                        + " -c fsync=off"
                        + " -c full_page_writes=off"
                        + " -c synchronous_commit=off"
                        + " -c autovacuum=off"
                        + " -c max_wal_senders=0"
                        + " -c wal_level=minimal"
                        + " -c logging_collector=off",
                    "-w",
                    "start"
                );
                started = true;
                return;
            } catch (IOException e) {
                lastFailure = e;
            }
        }
        throw lastFailure;
    }

    private String run(Duration timeout, String binary, String... args) throws IOException, InterruptedException {
        String executable = binDir != null ? binDir.resolve(binary).toString() : binary;
        String[] cmd = new String[args.length + 1];
        cmd[0] = executable;
        System.arraycopy(args, 0, cmd, 1, args.length);
        Process process = new ProcessBuilder(cmd).redirectErrorStream(true).start();

        // Drain stdout/stderr on a virtual thread so waitFor(timeout) enforces a real deadline even if a process hangs.
        AtomicReference<String> outputRef = new AtomicReference<>("");
        Thread drainer = Thread.ofVirtual().start(() -> {
            try (var stream = process.getInputStream()) {
                outputRef.set(new String(stream.readAllBytes(), StandardCharsets.UTF_8));
            } catch (IOException _) {
                // Stream closed on forcible destroy
            }
        });

        boolean finished = process.waitFor(timeout.toMillis(), TimeUnit.MILLISECONDS);
        if (!finished) {
            process.destroyForcibly();
            drainer.join(Duration.ofSeconds(2));
            throw new IOException("Timed out running " + executable + ": " + outputRef.get());
        }
        drainer.join();
        String output = outputRef.get();
        if (process.exitValue() != 0) {
            throw new IOException("Command failed (" + process.exitValue() + "): " + executable + "\n" + output);
        }
        return output;
    }

    static Path discoverPostgresBin(String configuredBin) throws IOException {
        if (configuredBin != null && !configuredBin.isBlank()) {
            Path p = Path.of(configuredBin);
            if (Files.isExecutable(p.resolve("postgres"))) {
                return p;
            }
            throw new IOException("Configured pgway.postgresBin does not contain postgres executable: " + p);
        }
        String env = System.getenv("PGWAY_POSTGRES_BIN");
        if (env != null && !env.isBlank()) {
            Path p = Path.of(env);
            if (Files.isExecutable(p.resolve("postgres"))) {
                return p;
            }
            throw new IOException("PGWAY_POSTGRES_BIN does not contain postgres executable: " + p);
        }
        List<Path> candidates = List.of(
            Path.of("/opt/homebrew/opt/postgresql@19/bin"),
            Path.of("/usr/local/opt/postgresql@19/bin"),
            Path.of("/usr/lib/postgresql/19/bin"),
            Path.of("/usr/pgsql-19/bin"),
            Path.of("/Applications/Postgres.app/Contents/Versions/19/bin")
        );
        for (Path candidate : candidates) {
            if (Files.isExecutable(candidate.resolve("postgres"))) {
                return candidate;
            }
        }
        return null;
    }

    @Override
    public synchronized void close() throws IOException {
        if (closed) {
            return;
        }
        IOException primaryFailure = null;
        try {
            if (started || Files.exists(dataDir().resolve("postmaster.pid"))) {
                try {
                    run(Duration.ofSeconds(30), "pg_ctl", "-D", dataDir().toString(), "-m", "immediate", "-w", "stop");
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    primaryFailure = new IOException("Interrupted stopping disposable PostgreSQL cluster", e);
                } catch (IOException e) {
                    primaryFailure = e;
                } finally {
                    started = false;
                }
            }
        } finally {
            try {
                if (Files.exists(directory)) {
                    try (var paths = Files.walk(directory)) {
                        for (Path p : paths.sorted(Comparator.reverseOrder()).toList()) {
                            Files.deleteIfExists(p);
                        }
                    }
                }
            } catch (IOException deleteFailure) {
                if (primaryFailure != null) {
                    primaryFailure.addSuppressed(deleteFailure);
                } else {
                    primaryFailure = deleteFailure;
                }
            } finally {
                closed = true;
                if (shutdownHookRegistered && Thread.currentThread() != shutdownHook) {
                    shutdownHookRegistered = false;
                    try {
                        Runtime.getRuntime().removeShutdownHook(shutdownHook);
                    } catch (IllegalStateException _) {
                        // JVM is already shutting down
                    }
                }
            }
        }
        if (primaryFailure != null) {
            throw primaryFailure;
        }
    }
}
