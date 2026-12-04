package io.dbguardian.spring.failover;

import io.dbguardian.core.datasource.DataSourceWrapper;
import io.dbguardian.core.recovery.DatabaseRecoverySettings;
import io.dbguardian.core.registry.DataSourceRegistry;
import io.dbguardian.dialect.postgresql.PostgreSqlDatabaseDialect;
import io.dbguardian.runtime.ClusterStatus;
import io.dbguardian.spring.runtime.ClusterRuntimeStateManager;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import javax.sql.DataSource;
import java.io.File;
import java.io.PrintWriter;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.logging.Logger;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class PostgreSqlFailbackTest {

    @Rule
    public final TemporaryFolder tempFolder = new TemporaryFolder();

    @Test
    public void promotesStandbyMasterBeforeRejoiningPromotedSlave() throws Exception {
        final File masterWritableMarker = new File(tempFolder.getRoot(), "master-primary.marker");
        final File rewindScript = createRewindVerificationScript(masterWritableMarker);

        final SimulatedPgNode masterNode = new SimulatedPgNode(true, "0/701ACD8", masterWritableMarker);
        final SimulatedPgNode slaveNode = new SimulatedPgNode(false, "0/701ACD8", null);

        DataSourceRegistry registry = new DataSourceRegistry();
        DataSourceWrapper master = wrap("master", "jdbc:postgresql://192.168.4.150:5432/appdb", true, masterNode);
        DataSourceWrapper slave = wrap("slave", "jdbc:postgresql://192.168.4.151:5432/appdb", false, slaveNode);
        registry.registerMaster("master", master);
        registry.registerSlave("slave", slave);

        ClusterRuntimeStateManager stateManager = new ClusterRuntimeStateManager();
        stateManager.initialize("pg-cluster", "master", "slave");

        DatabaseRecoverySettings recoverySettings = new DatabaseRecoverySettings();
        recoverySettings.setEnabled(true);
        recoverySettings.setKeepPromotedPrimary(false);
        recoverySettings.setDataDirectory(tempFolder.newFolder("master-pgdata").getAbsolutePath());
        recoverySettings.setFailbackDataDirectory(tempFolder.newFolder("slave-pgdata").getAbsolutePath());
        recoverySettings.setFailbackRemoteExecutionEnabled(false);
        recoverySettings.setFailbackScriptPath(rewindScript.getAbsolutePath());
        recoverySettings.setFailbackCommandTimeoutSeconds(30);

        FailoverController controller = new FailoverController(registry, null);
        controller.setRuntimeStateManager(stateManager);
        controller.setCurrentMasterId("master");
        controller.setReplicationUser("repl");
        controller.setReplicationPassword("secret");
        controller.setCatchupTimeoutSeconds(5);
        controller.setCatchupCheckIntervalSeconds(1);
        controller.setRecoverySettings(recoverySettings);

        // Simulate slave entering standby once failback script succeeds
        slaveNode.onReplicaStatusAfterMasterPromoted = masterWritableMarker;

        boolean restored = controller.restoreReplicationToPrimary(master, slave, "startup_postgresql_master_preferred");

        assertTrue("Expected failback replication restore to succeed after promoting standby master", restored);
        assertTrue("Expected SELECT pg_promote() on standby master before pg_rewind",
                masterNode.executedStatements.contains(PostgreSqlDatabaseDialect.PROMOTE_SQL));
        assertFalse("Master must no longer be in recovery", masterNode.inRecovery);
        assertEquals(ClusterStatus.MASTER_ACTIVE, stateManager.current().getStatus());
        assertEquals("master", stateManager.current().getActiveMasterId());
        assertEquals("slave", stateManager.current().getActiveReadNodeId());
    }

    @Test
    public void doesNotPromoteStandbyMasterWhenRejoinNodeHasNewerLsn() {
        SimulatedPgNode masterNode = new SimulatedPgNode(true, "0/701ACD8", null);
        SimulatedPgNode slaveNode = new SimulatedPgNode(false, "0/701B000", null);

        DataSourceRegistry registry = new DataSourceRegistry();
        DataSourceWrapper master = wrap("master", "jdbc:postgresql://192.168.4.150:5432/appdb", true, masterNode);
        DataSourceWrapper slave = wrap("slave", "jdbc:postgresql://192.168.4.151:5432/appdb", false, slaveNode);
        registry.registerMaster("master", master);
        registry.registerSlave("slave", slave);

        ClusterRuntimeStateManager stateManager = new ClusterRuntimeStateManager();
        stateManager.initialize("pg-cluster", "master", "slave");

        FailoverController controller = new FailoverController(registry, null);
        controller.setRuntimeStateManager(stateManager);
        controller.setCurrentMasterId("master");

        boolean restored = controller.restoreReplicationToPrimary(master, slave, "startup_postgresql_master_preferred");

        assertFalse("Must not promote stale standby master ahead of newer primary slave", restored);
        assertFalse(masterNode.executedStatements.contains(PostgreSqlDatabaseDialect.PROMOTE_SQL));
        assertTrue(masterNode.inRecovery);
        assertEquals(ClusterStatus.SLAVE_PROMOTED, stateManager.current().getStatus());
        assertEquals("slave", stateManager.current().getActiveMasterId());
        assertEquals("master", stateManager.current().getPendingOriginalMasterId());
    }

    @Test
    public void blocksReadsFromUnrewoundPrimarySlaveWhenMasterIsActive() {
        SimulatedPgNode masterNode = new SimulatedPgNode(false, "0/701ACD8", null);
        SimulatedPgNode unrewoundSlaveNode = new SimulatedPgNode(false, "0/701ACD8", null);

        DataSourceRegistry registry = new DataSourceRegistry();
        DataSourceWrapper master = wrap("master", "jdbc:postgresql://192.168.4.150:5432/appdb", true, masterNode);
        DataSourceWrapper slave = wrap("slave", "jdbc:postgresql://192.168.4.151:5432/appdb", false, unrewoundSlaveNode);
        registry.registerMaster("master", master);
        registry.registerSlave("slave", slave);

        ClusterRuntimeStateManager stateManager = new ClusterRuntimeStateManager();
        stateManager.initialize("pg-cluster", "master", "slave");

        FailoverController controller = new FailoverController(registry, null);
        controller.setRuntimeStateManager(stateManager);
        controller.setCurrentMasterId("master");

        DataSourceHealthChecker checker = new DataSourceHealthChecker(registry, controller);
        checker.setRuntimeStateManager(stateManager);
        checker.setMasterCheckIntervalSeconds(3600);
        checker.setSlaveCheckIntervalSeconds(3600);
        try {
            checker.startHealthChecksAfterInitialization();
            checker.triggerHealthCheck();
        } finally {
            checker.stopHealthChecks();
        }

        assertFalse("Standalone primary slave must not be treated as a healthy replica of master", slave.isAvailable());
        assertTrue(stateManager.current().isSlaveReadsBlocked());
        assertEquals("master", stateManager.resolveLookupKey(false, true));
    }

    @Test
    public void dialectRequiresBothIoAndSqlStreaming() {
        PostgreSqlDatabaseDialect dialect = new PostgreSqlDatabaseDialect();
        assertTrue(dialect.isReplicaRunning("streaming", "streaming"));
        assertFalse(dialect.isReplicaRunning("disconnected", "streaming"));
        assertFalse(dialect.isReplicaRunning("primary", "primary"));
    }

    @Test
    public void promotesReachableStandbySlaveWhenMasterCrashesEvenIfSlaveReplicationDroppedFirst() {
        SimulatedPgNode masterNode = new SimulatedPgNode(false, "0/701ACD8", null);
        SimulatedPgNode slaveNode = new SimulatedPgNode(true, "0/701ACD8", null);

        DataSourceRegistry registry = new DataSourceRegistry();
        DataSourceWrapper master = wrap("master", "jdbc:postgresql://192.168.4.150:5432/appdb", true, masterNode);
        DataSourceWrapper slave = wrap("slave", "jdbc:postgresql://192.168.4.151:5432/appdb", false, slaveNode);
        registry.registerMaster("master", master);
        registry.registerSlave("slave", slave);

        // Simulate checkSlaves() observing disconnected WAL receiver right before checkMasters() runs
        slaveNode.walReceiverStatus = "disconnected";
        registry.updateSlaveAvailability("slave", false);
        registry.updateMasterAvailability("master", false);
        masterNode.reachable = false;

        ClusterRuntimeStateManager stateManager = new ClusterRuntimeStateManager();
        stateManager.initialize("pg-cluster", "master", "slave");

        FailoverController controller = new FailoverController(registry, null);
        controller.setRuntimeStateManager(stateManager);
        controller.setCurrentMasterId("master");

        controller.handleMasterFailure("master");

        assertTrue("Expected SELECT pg_promote() on reachable standby slave",
                slaveNode.executedStatements.contains(PostgreSqlDatabaseDialect.PROMOTE_SQL));
        assertFalse("Promoted slave must exit recovery mode", slaveNode.inRecovery);
        assertEquals(ClusterStatus.SLAVE_PROMOTED, stateManager.current().getStatus());
        assertEquals("slave", stateManager.current().getActiveMasterId());
        assertEquals("master", stateManager.current().getPendingOriginalMasterId());
        assertEquals("slave", stateManager.resolveLookupKey(false, false));
        assertEquals("slave", stateManager.resolveLookupKey(false, true));

        // Guard against accidental self-reference in promoteStartupSlaveToPrimary
        controller.promoteStartupSlaveToPrimary(slave, "slave", "periodic_orchestration_guard_test");
        assertEquals("master", stateManager.current().getPendingOriginalMasterId());
    }

    @Test
    public void healthCheckDuringOriginalMasterRewindDoesNotTriggerPingPongFailover() throws Exception {
        final File masterRewoundMarker = new File(tempFolder.getRoot(), "master-rewound.marker");
        final File masterPromotedMarker = new File(tempFolder.getRoot(), "master-promoted.marker");
        final File masterRewindScript = createMasterCatchupScript(masterRewoundMarker);
        final File slaveFailbackScript = createRewindVerificationScript(masterPromotedMarker);

        final SimulatedPgNode masterNode = new SimulatedPgNode(false, "0/701D528", masterPromotedMarker);
        final SimulatedPgNode slaveNode = new SimulatedPgNode(false, "0/701D528", null);

        DataSourceRegistry registry = new DataSourceRegistry();
        DataSourceWrapper master = wrap("master", "jdbc:postgresql://192.168.4.150:5432/appdb", true, masterNode);
        DataSourceWrapper slave = wrap("slave", "jdbc:postgresql://192.168.4.151:5432/appdb", false, slaveNode);
        registry.registerMaster("master", master);
        registry.registerSlave("slave", slave);

        ClusterRuntimeStateManager stateManager = new ClusterRuntimeStateManager();
        stateManager.initialize("pg-cluster", "master", "slave");
        stateManager.markSlavePromoted("slave", "master", "master_failure_detected");
        stateManager.moveToRecoveryStage(ClusterStatus.RECOVERING_ORIGINAL_MASTER, "master", "slave", "original_master_recovered");

        DatabaseRecoverySettings recoverySettings = new DatabaseRecoverySettings();
        recoverySettings.setEnabled(true);
        recoverySettings.setKeepPromotedPrimary(false);
        recoverySettings.setDataDirectory(tempFolder.newFolder("master-data").getAbsolutePath());
        recoverySettings.setRemoteExecutionEnabled(false);
        recoverySettings.setScriptPath(masterRewindScript.getAbsolutePath());
        recoverySettings.setFailbackDataDirectory(tempFolder.newFolder("slave-data").getAbsolutePath());
        recoverySettings.setFailbackRemoteExecutionEnabled(false);
        recoverySettings.setFailbackScriptPath(slaveFailbackScript.getAbsolutePath());

        final FailoverController controller = new FailoverController(registry, null);
        controller.setRuntimeStateManager(stateManager);
        controller.setCurrentMasterId("slave");
        controller.setReplicationUser("repl");
        controller.setReplicationPassword("secret");
        controller.setCatchupTimeoutSeconds(5);
        controller.setCatchupCheckIntervalSeconds(1);
        controller.setRecoverySettings(recoverySettings);

        masterNode.onReplicaStatusAfterMasterPromoted = masterRewoundMarker;
        slaveNode.onReplicaStatusAfterMasterPromoted = masterPromotedMarker;

        final DataSourceHealthChecker checker = new DataSourceHealthChecker(registry, controller);
        checker.setRuntimeStateManager(stateManager);
        checker.setMasterCheckIntervalSeconds(3600);
        checker.setSlaveCheckIntervalSeconds(3600);
        checker.startHealthChecksAfterInitialization();
        try {
            // Simulate master momentarily unreachable while pg_rewind stops it during recovery
            masterNode.reachable = false;
            checker.triggerHealthCheck();
            assertEquals("Health check during recovery must not mark cluster DEGRADED",
                    ClusterStatus.RECOVERING_ORIGINAL_MASTER, stateManager.current().getStatus());

            masterNode.reachable = true;
            assertTrue(controller.recoverOriginalMasterAndRestoreReplication("periodic_orchestration", true));

            // Even a stale handleMasterFailure("master") arriving right after recovery must be ignored
            controller.handleMasterFailure("master");

            assertEquals(ClusterStatus.MASTER_ACTIVE, stateManager.current().getStatus());
            assertEquals("master", stateManager.current().getActiveMasterId());
            assertEquals("slave", stateManager.current().getActiveReadNodeId());
            assertTrue(master.isAvailable());
            assertTrue(slave.isAvailable());
        } finally {
            checker.stopHealthChecks();
        }
    }

    private File createMasterCatchupScript(File rewoundMarker) throws Exception {
        boolean windows = System.getProperty("os.name", "").toLowerCase(Locale.ENGLISH).contains("win");
        if (windows) {
            File script = new File(tempFolder.getRoot(), "master-catchup.bat");
            String content = "@echo off\r\n"
                    + "type nul > \"" + rewoundMarker.getAbsolutePath() + "\"\r\n"
                    + "echo [INFO] old node recovered as standby\r\n"
                    + "exit /b 0\r\n";
            Files.write(script.toPath(), content.getBytes(StandardCharsets.UTF_8));
            return script;
        }
        File script = new File(tempFolder.getRoot(), "master-catchup.sh");
        String content = "#!/usr/bin/env bash\n"
                + "touch '" + rewoundMarker.getAbsolutePath() + "'\n"
                + "echo '[INFO] old node recovered as standby'\n"
                + "exit 0\n";
        Files.write(script.toPath(), content.getBytes(StandardCharsets.UTF_8));
        script.setExecutable(true);
        return script;
    }

    private File createRewindVerificationScript(File masterWritableMarker) throws Exception {
        boolean windows = System.getProperty("os.name", "").toLowerCase(Locale.ENGLISH).contains("win");
        if (windows) {
            File script = new File(tempFolder.getRoot(), "verify-rewind.bat");
            String content = "@echo off\r\n"
                    + "echo [INFO] check new primary status\r\n"
                    + "if not exist \"" + masterWritableMarker.getAbsolutePath() + "\" (\r\n"
                    + "  echo [ERROR] new primary is not writable 1>&2\r\n"
                    + "  exit /b 1\r\n"
                    + ")\r\n"
                    + "echo [INFO] old node recovered as standby\r\n"
                    + "exit /b 0\r\n";
            Files.write(script.toPath(), content.getBytes(StandardCharsets.UTF_8));
            return script;
        }
        File script = new File(tempFolder.getRoot(), "verify-rewind.sh");
        String content = "#!/usr/bin/env bash\n"
                + "echo '[INFO] check new primary status'\n"
                + "if [ ! -f '" + masterWritableMarker.getAbsolutePath() + "' ]; then\n"
                + "  echo '[ERROR] new primary is not writable' >&2\n"
                + "  exit 1\n"
                + "fi\n"
                + "echo '[INFO] old node recovered as standby'\n"
                + "exit 0\n";
        Files.write(script.toPath(), content.getBytes(StandardCharsets.UTF_8));
        script.setExecutable(true);
        return script;
    }

    private static DataSourceWrapper wrap(String id, String url, boolean master, final SimulatedPgNode node) {
        DataSource dataSource = new StubDataSource(node);
        return new DataSourceWrapper(id, url, "postgres", "secret", PostgreSqlDatabaseDialect.DRIVER_CLASS_NAME, 100, 100, master, dataSource);
    }

    private static final class StubDataSource implements DataSource {
        private final SimulatedPgNode node;

        private StubDataSource(SimulatedPgNode node) {
            this.node = node;
        }

        @Override
        public Connection getConnection() throws SQLException {
            return node.newConnection();
        }

        @Override
        public Connection getConnection(String username, String password) throws SQLException {
            return node.newConnection();
        }

        @Override
        public PrintWriter getLogWriter() {
            return null;
        }

        @Override
        public void setLogWriter(PrintWriter out) {
        }

        @Override
        public void setLoginTimeout(int seconds) {
        }

        @Override
        public int getLoginTimeout() {
            return 0;
        }

        @Override
        public Logger getParentLogger() {
            return Logger.getGlobal();
        }

        @Override
        public <T> T unwrap(Class<T> iface) throws SQLException {
            throw new SQLException("Unsupported");
        }

        @Override
        public boolean isWrapperFor(Class<?> iface) {
            return false;
        }
    }

    private static final class SimulatedPgNode {
        private volatile boolean inRecovery;
        private volatile boolean reachable = true;
        private volatile String walReceiverStatus = "streaming";
        private final String lsn;
        private final File promoteMarkerFile;
        private volatile File onReplicaStatusAfterMasterPromoted;
        private final List<String> executedStatements = Collections.synchronizedList(new ArrayList<String>());

        private SimulatedPgNode(boolean inRecovery, String lsn, File promoteMarkerFile) {
            this.inRecovery = inRecovery;
            this.lsn = lsn;
            this.promoteMarkerFile = promoteMarkerFile;
        }

        private Connection newConnection() throws SQLException {
            if (!reachable) {
                throw new SQLException("Connection refused", "08001");
            }
            return (Connection) Proxy.newProxyInstance(
                    SimulatedPgNode.class.getClassLoader(),
                    new Class<?>[]{Connection.class},
                    new InvocationHandler() {
                        @Override
                        public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
                            String name = method.getName();
                            if ("createStatement".equals(name)) {
                                return newStatement();
                            }
                            if ("isValid".equals(name)) {
                                return Boolean.TRUE;
                            }
                            if ("close".equals(name)) {
                                return null;
                            }
                            if ("isClosed".equals(name)) {
                                return Boolean.FALSE;
                            }
                            return defaultValue(method.getReturnType());
                        }
                    });
        }

        private Statement newStatement() {
            return (Statement) Proxy.newProxyInstance(
                    SimulatedPgNode.class.getClassLoader(),
                    new Class<?>[]{Statement.class},
                    new InvocationHandler() {
                        @Override
                        public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
                            String name = method.getName();
                            if ("execute".equals(name) && args != null && args.length > 0) {
                                String sql = String.valueOf(args[0]);
                                executedStatements.add(sql);
                                if (PostgreSqlDatabaseDialect.PROMOTE_SQL.equalsIgnoreCase(sql.trim())) {
                                    inRecovery = false;
                                    if (promoteMarkerFile != null) {
                                        Files.write(promoteMarkerFile.toPath(), "primary".getBytes(StandardCharsets.UTF_8));
                                    }
                                }
                                return Boolean.TRUE;
                            }
                            if ("executeQuery".equals(name) && args != null && args.length > 0) {
                                String sql = String.valueOf(args[0]);
                                executedStatements.add(sql);
                                return handleQuery(sql);
                            }
                            if ("close".equals(name)) {
                                return null;
                            }
                            return defaultValue(method.getReturnType());
                        }
                    });
        }

        private ResultSet handleQuery(String sql) {
            File marker = onReplicaStatusAfterMasterPromoted;
            if (marker != null && marker.isFile()) {
                onReplicaStatusAfterMasterPromoted = null;
                inRecovery = true;
            }
            String lower = sql.toLowerCase(Locale.ENGLISH);
            if (lower.contains("replica_io_running")) {
                final String ioRole = inRecovery ? walReceiverStatus : "primary";
                final String sqlRole = inRecovery ? "streaming" : "primary";
                return singleRowResultSet(new String[]{"replica_io_running", "replica_sql_running", "replay_lag_seconds", "executed_position"},
                        new Object[]{ioRole, sqlRole, "0", lsn});
            }
            if (lower.contains("executed_position")) {
                return singleRowResultSet(new String[]{"executed_position"}, new Object[]{lsn});
            }
            if (lower.contains("pg_is_in_recovery")) {
                return singleRowResultSet(new String[]{"pg_is_in_recovery"}, new Object[]{Boolean.valueOf(inRecovery)});
            }
            return singleRowResultSet(new String[]{"?column?"}, new Object[]{Integer.valueOf(1)});
        }

        private static ResultSet singleRowResultSet(final String[] columns, final Object[] values) {
            return (ResultSet) Proxy.newProxyInstance(
                    SimulatedPgNode.class.getClassLoader(),
                    new Class<?>[]{ResultSet.class},
                    new InvocationHandler() {
                        private int row = -1;

                        @Override
                        public Object invoke(Object proxy, Method method, Object[] args) {
                            String name = method.getName();
                            if ("next".equals(name)) {
                                row++;
                                return Boolean.valueOf(row == 0);
                            }
                            if ("wasNull".equals(name)) {
                                return Boolean.FALSE;
                            }
                            if ("close".equals(name)) {
                                return null;
                            }
                            if ("getBoolean".equals(name)) {
                                Object val = lookup(args[0]);
                                return val instanceof Boolean ? val : Boolean.valueOf(String.valueOf(val));
                            }
                            if ("getString".equals(name)) {
                                Object val = lookup(args[0]);
                                return val == null ? null : String.valueOf(val);
                            }
                            return defaultValue(method.getReturnType());
                        }

                        private Object lookup(Object key) {
                            if (key instanceof Integer) {
                                int index = ((Integer) key).intValue() - 1;
                                return index >= 0 && index < values.length ? values[index] : null;
                            }
                            String col = String.valueOf(key);
                            for (int i = 0; i < columns.length; i++) {
                                if (columns[i].equalsIgnoreCase(col)) {
                                    return values[i];
                                }
                            }
                            return null;
                        }
                    });
        }

        private static Object defaultValue(Class<?> returnType) {
            if (!returnType.isPrimitive()) {
                return null;
            }
            if (boolean.class.equals(returnType)) {
                return Boolean.FALSE;
            }
            if (int.class.equals(returnType)) {
                return Integer.valueOf(0);
            }
            if (long.class.equals(returnType)) {
                return Long.valueOf(0L);
            }
            return null;
        }
    }
}
