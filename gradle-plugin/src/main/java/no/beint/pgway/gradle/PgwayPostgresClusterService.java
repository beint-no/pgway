package no.beint.pgway.gradle;

import java.io.IOException;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.HashMap;
import java.util.Map;
import javax.sql.DataSource;
import org.gradle.api.services.BuildService;
import org.gradle.api.services.BuildServiceParameters;

/**
 * Build-scoped Gradle {@link BuildService} that shares a single disposable PostgreSQL 19+
 * cluster across all {@link VerifyPgwayMigrationsTask} executions in a build.
 *
 * <p>Each task receives its own fresh, isolated database on the shared cluster, avoiding
 * repeated {@code initdb} and postmaster startup/shutdown overhead in multi-module builds.
 * Clusters are started lazily on first verification task execution and closed automatically
 * when the build completes.
 */
public abstract class PgwayPostgresClusterService
        implements BuildService<BuildServiceParameters.None>, AutoCloseable {

    static final String SERVICE_NAME = "pgwayPostgresCluster";

    private final Map<String, DisposablePostgresCluster> clustersByBin = new HashMap<>();

    DataSource allocateFreshDatabase(String configuredBin) throws IOException, SQLException, InterruptedException {
        DisposablePostgresCluster cluster = getOrStartCluster(configuredBin);
        String database = cluster.allocateFreshDatabase();
        return cluster.dataSource(database);
    }

    synchronized int startedClusterCount() {
        return clustersByBin.size();
    }

    private synchronized DisposablePostgresCluster getOrStartCluster(String configuredBin)
            throws IOException, InterruptedException {
        Path resolved = DisposablePostgresCluster.discoverPostgresBin(configuredBin);
        String key = resolved != null ? resolved.toAbsolutePath().normalize().toString() : "";
        DisposablePostgresCluster existing = clustersByBin.get(key);
        if (existing != null) {
            return existing;
        }
        DisposablePostgresCluster created = new DisposablePostgresCluster(configuredBin);
        clustersByBin.put(key, created);
        return created;
    }

    @Override
    public synchronized void close() throws IOException {
        IOException primaryFailure = null;
        for (DisposablePostgresCluster cluster : clustersByBin.values()) {
            try {
                cluster.close();
            } catch (IOException e) {
                if (primaryFailure == null) {
                    primaryFailure = e;
                } else {
                    primaryFailure.addSuppressed(e);
                }
            }
        }
        clustersByBin.clear();
        if (primaryFailure != null) {
            throw primaryFailure;
        }
    }
}
