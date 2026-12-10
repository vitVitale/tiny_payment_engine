package com.tpe.invariantchecker.job;

import com.tpe.invariantchecker.ProductionChecks;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;

/**
 * The databases the checks read: read-only connections to each service's standby, never the primary
 * (specs/26-observability.md §12). A connection to a primary fails the check that asked for it, so a job pointed at
 * the wrong host stops reporting and alerts as {@code InvariantCheckStale} instead of loading the primary. A database
 * that is down fails only the checks that read it; the job starts without it.
 */
public final class StandbyDatabases implements ProductionChecks.Databases, AutoCloseable {

    private final HikariDataSource payments;
    private final HikariDataSource ledger;
    private final HikariDataSource csm;
    private final boolean allowPrimary;

    /**
     * @param localProfile whether the {@code local} profile is active: the only one that may read a primary
     */
    public StandbyDatabases(InvariantCheckerProperties properties, boolean localProfile) {
        if (properties.allowPrimary() && !localProfile) {
            throw new IllegalStateException("tpe.invariant-checker.allow-primary is for the local profile only: "
                    + "the checks read standbys (26 §12)");
        }
        this.payments = dataSource("payments", properties.payments(), properties.connectionTimeout());
        this.ledger = dataSource("ledger", properties.ledger(), properties.connectionTimeout());
        this.csm = dataSource("csm", properties.csm(), properties.connectionTimeout());
        this.allowPrimary = properties.allowPrimary();
    }

    @Override
    public Connection payments() throws SQLException {
        return standby(payments);
    }

    @Override
    public Connection ledger() throws SQLException {
        return standby(ledger);
    }

    @Override
    public Connection gateway() throws SQLException {
        return standby(csm);
    }

    @Override
    public void close() {
        payments.close();
        ledger.close();
        csm.close();
    }

    private Connection standby(HikariDataSource dataSource) throws SQLException {
        Connection connection = dataSource.getConnection();
        try {
            if (!allowPrimary && !inRecovery(connection)) {
                throw new SQLException(dataSource.getPoolName() + " is not a standby: the checks never read a primary "
                        + "(26 §12); tpe.invariant-checker.allow-primary is for the local profile only");
            }
            return connection;
        } catch (SQLException | RuntimeException e) {
            connection.close();
            throw e;
        }
    }

    private static boolean inRecovery(Connection connection) throws SQLException {
        try (var statement = connection.createStatement();
                var rs = statement.executeQuery("SELECT pg_is_in_recovery()")) {
            return rs.next() && rs.getBoolean(1);
        }
    }

    private static HikariDataSource dataSource(String name, InvariantCheckerProperties.Database database,
            Duration connectionTimeout) {
        var config = new HikariConfig();
        config.setPoolName("invariant-checker-" + name);
        config.setJdbcUrl(database.url());
        config.setUsername(database.username());
        config.setPassword(database.password());
        config.setReadOnly(true);
        config.setMaximumPoolSize(4);
        config.setMinimumIdle(0);
        config.setConnectionTimeout(connectionTimeout.toMillis());
        // a database that is down fails its checks, not the job's start
        config.setInitializationFailTimeout(-1);
        return new HikariDataSource(config);
    }
}
