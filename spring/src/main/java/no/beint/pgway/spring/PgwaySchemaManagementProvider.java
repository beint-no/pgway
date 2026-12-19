package no.beint.pgway.spring;

import javax.sql.DataSource;
import no.beint.pgway.Pgway;
import org.springframework.boot.jdbc.SchemaManagement;
import org.springframework.boot.jdbc.SchemaManagementProvider;

/** Reports {@link SchemaManagement#MANAGED} for any {@link DataSource} managed by a {@link Pgway} bean. */
public final class PgwaySchemaManagementProvider implements SchemaManagementProvider {
    private final Iterable<Pgway> pgwayInstances;

    public PgwaySchemaManagementProvider(Iterable<Pgway> pgwayInstances) {
        this.pgwayInstances = pgwayInstances;
    }

    @Override
    public SchemaManagement getSchemaManagement(DataSource dataSource) {
        if (dataSource == null) {
            return SchemaManagement.UNMANAGED;
        }
        for (Pgway pgway : pgwayInstances) {
            if (dataSource.equals(pgway.config().dataSource())) {
                return SchemaManagement.MANAGED;
            }
        }
        return SchemaManagement.UNMANAGED;
    }
}
