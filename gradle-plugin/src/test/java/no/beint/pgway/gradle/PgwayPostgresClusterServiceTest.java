package no.beint.pgway.gradle;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import javax.sql.DataSource;
import org.gradle.api.services.BuildServiceParameters;
import org.junit.jupiter.api.Test;

class PgwayPostgresClusterServiceTest {

    private static PgwayPostgresClusterService newService() {
        return new PgwayPostgresClusterService() {
            @Override
            public BuildServiceParameters.None getParameters() {
                return null;
            }
        };
    }

    @Test
    void sharesSingleClusterWithIsolatedDatabasesUnderConcurrentAllocations() throws Exception {
        int workers = 4;
        CountDownLatch ready = new CountDownLatch(workers);
        CountDownLatch start = new CountDownLatch(1);

        try (PgwayPostgresClusterService service = newService();
             ExecutorService pool = Executors.newFixedThreadPool(workers)) {
            List<Future<String>> futures = new ArrayList<>(workers);
            for (int i = 0; i < workers; i++) {
                final int workerId = i;
                Callable<String> task = () -> {
                    ready.countDown();
                    start.await();
                    DataSource ds = service.allocateFreshDatabase(null);
                    try (Connection conn = ds.getConnection(); Statement stmt = conn.createStatement()) {
                        stmt.execute("CREATE TABLE accounts (id int PRIMARY KEY, owner text NOT NULL)");
                        stmt.execute("INSERT INTO accounts VALUES (1, 'worker-" + workerId + "')");
                        String dbName;
                        try (ResultSet rs = stmt.executeQuery("SELECT current_database(), (SELECT owner FROM accounts WHERE id = 1)")) {
                            assertTrue(rs.next());
                            dbName = rs.getString(1);
                            assertEquals("worker-" + workerId, rs.getString(2));
                        }
                        return dbName;
                    }
                };
                futures.add(pool.submit(task));
            }
            ready.await();
            start.countDown();

            Set<String> databases = new HashSet<>();
            for (Future<String> future : futures) {
                databases.add(future.get());
            }
            assertEquals(workers, databases.size(), "Each caller must get a distinct database: " + databases);
            assertEquals(1, service.startedClusterCount(), "All callers must share one PostgreSQL cluster");

            // Passing the explicitly discovered bin path must reuse the same cluster key.
            Path discovered = DisposablePostgresCluster.discoverPostgresBin(null);
            if (discovered != null) {
                DataSource extra = service.allocateFreshDatabase(discovered.toString());
                try (Connection conn = extra.getConnection(); Statement stmt = conn.createStatement();
                     ResultSet rs = stmt.executeQuery("SELECT current_database()")) {
                    assertTrue(rs.next());
                    assertTrue(databases.add(rs.getString(1)));
                }
                assertEquals(1, service.startedClusterCount());
            }
        }
    }
}
