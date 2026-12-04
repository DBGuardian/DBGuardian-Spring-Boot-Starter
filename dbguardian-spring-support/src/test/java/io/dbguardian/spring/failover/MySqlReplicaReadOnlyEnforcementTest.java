package io.dbguardian.spring.failover;

import io.dbguardian.core.GtidConsistencyInspector;
import io.dbguardian.core.datasource.DataSourceWrapper;
import io.dbguardian.core.registry.DataSourceRegistry;
import io.dbguardian.dialect.mysql.MysqlDatabaseDialect;
import io.dbguardian.model.RoutingContext;
import io.dbguardian.runtime.ClusterStatus;
import io.dbguardian.spring.DbGuardianRoutingDataSource;
import io.dbguardian.spring.RoutingContextHolder;
import io.dbguardian.spring.runtime.ClusterRuntimeStateManager;
import org.junit.Test;

import javax.sql.DataSource;
import java.io.PrintWriter;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.logging.Logger;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class MySqlReplicaReadOnlyEnforcementTest {

    @Test
    public void repairsWritableMySqlReplicaWithBothReadOnlyAndSuperReadOnly() {
        SimulatedMySqlNode masterNode = new SimulatedMySqlNode(false, false, false, false);
        // Simulate a replica where read_only=ON but super_read_only=OFF (root can still write!)
        SimulatedMySqlNode slaveNode = new SimulatedMySqlNode(true, true, false, false);

        DataSourceRegistry registry = new DataSourceRegistry();
        DataSourceWrapper master = wrap("master", "jdbc:mysql://192.168.4.150:3306/dbguardian_test", true, masterNode);
        DataSourceWrapper slave = wrap("slave", "jdbc:mysql://192.168.4.151:3306/dbguardian_test", false, slaveNode);
        registry.registerMaster("master", master);
        registry.registerSlave("slave", slave);

        ClusterRuntimeStateManager stateManager = new ClusterRuntimeStateManager();
        stateManager.initialize("test-cluster", "master", "slave");

        FailoverController failoverController = new FailoverController(registry, null);
        failoverController.setCurrentMasterId("master");
        failoverController.setRuntimeStateManager(stateManager);

        DataSourceHealthChecker checker = new DataSourceHealthChecker(registry, failoverController);
        checker.setRuntimeStateManager(stateManager);
        checker.setMasterCheckIntervalSeconds(3600);
        checker.setSlaveCheckIntervalSeconds(3600);
        try {
            checker.startHealthChecksAfterInitialization();
            checker.triggerHealthCheck();
        } finally {
            checker.stopHealthChecks();
        }

        assertTrue("Expected SET GLOBAL READ_ONLY=ON on writable replica",
                slaveNode.executedStatements.contains(MysqlDatabaseDialect.ENABLE_READ_ONLY_SQL));
        assertTrue("Expected SET GLOBAL SUPER_READ_ONLY=ON on writable replica",
                slaveNode.executedStatements.contains(MysqlDatabaseDialect.ENABLE_SUPER_READ_ONLY_SQL));
        assertTrue(slaveNode.readOnly);
        assertTrue(slaveNode.superReadOnly);
        assertTrue(slave.isAvailable());
        assertEquals(ClusterStatus.MASTER_ACTIVE, stateManager.current().getStatus());
    }

    @Test
    public void fencesReplicaReadsWhenGlobalReadOnlyCannotBeEnabled() {
        SimulatedMySqlNode masterNode = new SimulatedMySqlNode(false, false, false, false);
        SimulatedMySqlNode slaveNode = new SimulatedMySqlNode(true, false, false, true);

        DataSourceRegistry registry = new DataSourceRegistry();
        DataSourceWrapper master = wrap("master", "jdbc:mysql://192.168.4.150:3306/dbguardian_test", true, masterNode);
        DataSourceWrapper slave = wrap("slave", "jdbc:mysql://192.168.4.151:3306/dbguardian_test", false, slaveNode);
        registry.registerMaster("master", master);
        registry.registerSlave("slave", slave);

        ClusterRuntimeStateManager stateManager = new ClusterRuntimeStateManager();
        stateManager.initialize("test-cluster", "master", "slave");

        FailoverController failoverController = new FailoverController(registry, null);
        failoverController.setCurrentMasterId("master");
        failoverController.setRuntimeStateManager(stateManager);

        DataSourceHealthChecker checker = new DataSourceHealthChecker(registry, failoverController);
        checker.setRuntimeStateManager(stateManager);
        checker.setMasterCheckIntervalSeconds(3600);
        checker.setSlaveCheckIntervalSeconds(3600);
        try {
            checker.startHealthChecksAfterInitialization();
            checker.triggerHealthCheck();
        } finally {
            checker.stopHealthChecks();
        }

        assertFalse("Unfenced writable replica must be removed from read pool", slave.isAvailable());
        assertTrue(stateManager.current().isSlaveReadsBlocked());
        assertEquals("master", stateManager.resolveLookupKey(false, true));
    }

    @Test
    public void doesNotForceReadOnlyOnPromotedSlaveMaster() {
        SimulatedMySqlNode masterNode = new SimulatedMySqlNode(false, false, false, false);
        SimulatedMySqlNode promotedSlaveNode = new SimulatedMySqlNode(false, false, false, false);

        DataSourceRegistry registry = new DataSourceRegistry();
        DataSourceWrapper master = wrap("master", "jdbc:mysql://192.168.4.150:3306/dbguardian_test", true, masterNode);
        DataSourceWrapper slave = wrap("slave", "jdbc:mysql://192.168.4.151:3306/dbguardian_test", false, promotedSlaveNode);
        registry.registerMaster("master", master);
        registry.registerSlave("slave", slave);
        registry.updateMasterAvailability("master", false);

        ClusterRuntimeStateManager stateManager = new ClusterRuntimeStateManager();
        stateManager.initialize("test-cluster", "master", "slave");
        stateManager.markSlavePromoted("slave", "master", "test_promoted");

        FailoverController failoverController = new FailoverController(registry, null);
        failoverController.setCurrentMasterId("slave");
        failoverController.setRuntimeStateManager(stateManager);

        DataSourceHealthChecker checker = new DataSourceHealthChecker(registry, failoverController);
        checker.setRuntimeStateManager(stateManager);
        checker.setMasterCheckIntervalSeconds(3600);
        checker.setSlaveCheckIntervalSeconds(3600);
        try {
            checker.startHealthChecksAfterInitialization();
            checker.triggerHealthCheck();
        } finally {
            checker.stopHealthChecks();
        }

        assertFalse(promotedSlaveNode.readOnly);
        assertFalse(promotedSlaveNode.superReadOnly);
        assertFalse(promotedSlaveNode.executedStatements.contains(MysqlDatabaseDialect.ENABLE_READ_ONLY_SQL));
    }

    @Test
    public void promotesReplicaImmediatelyWithoutBlockingOnUnreachableMaster() {
        SimulatedMySqlNode deadMasterNode = new SimulatedMySqlNode(false, false, false, false);
        deadMasterNode.reachable = false;
        SimulatedMySqlNode healthySlaveNode = new SimulatedMySqlNode(true, true, true, false);

        DataSourceRegistry registry = new DataSourceRegistry();
        DataSourceWrapper master = wrap("master", "jdbc:mysql://192.168.4.150:3306/dbguardian_test", true, deadMasterNode);
        DataSourceWrapper slave = wrap("slave", "jdbc:mysql://192.168.4.151:3306/dbguardian_test", false, healthySlaveNode);
        registry.registerMaster("master", master);
        registry.registerSlave("slave", slave);

        ClusterRuntimeStateManager stateManager = new ClusterRuntimeStateManager();
        stateManager.initialize("test-cluster", "master", "slave");

        FailoverController failoverController = new FailoverController(registry, null);
        failoverController.setCurrentMasterId("master");
        failoverController.setRuntimeStateManager(stateManager);

        DataSourceHealthChecker checker = new DataSourceHealthChecker(registry, failoverController);
        checker.setRuntimeStateManager(stateManager);
        checker.setMasterCheckIntervalSeconds(3600);
        checker.setSlaveCheckIntervalSeconds(3600);
        try {
            checker.startHealthChecksAfterInitialization();
            checker.triggerHealthCheck();
        } finally {
            checker.stopHealthChecks();
        }

        assertEquals(ClusterStatus.SLAVE_PROMOTED, stateManager.current().getStatus());
        assertEquals("slave", stateManager.current().getActiveMasterId());
        assertEquals("slave", stateManager.resolveLookupKey(false, false));
        assertEquals("slave", stateManager.resolveLookupKey(false, true));
        assertFalse("Promoted slave must be writable", healthySlaveNode.readOnly);
        assertFalse("Promoted slave must disable super_read_only", healthySlaveNode.superReadOnly);
        assertTrue("Dead master must not receive synchronous demotion SQL", deadMasterNode.executedStatements.isEmpty());
    }

    @Test
    public void slaveOutageFallsBackToMasterWithoutExtraProbesAndRecoversBackToSlave() {
        SimulatedMySqlNode masterNode = new SimulatedMySqlNode(false, false, false, false);
        SimulatedMySqlNode slaveNode = new SimulatedMySqlNode(true, true, true, false);

        DataSourceRegistry registry = new DataSourceRegistry();
        DataSourceWrapper master = wrap("master", "jdbc:mysql://192.168.4.150:3306/dbguardian_test", true, masterNode);
        DataSourceWrapper slave = wrap("slave", "jdbc:mysql://192.168.4.151:3306/dbguardian_test", false, slaveNode);
        registry.registerMaster("master", master);
        registry.registerSlave("slave", slave);

        ClusterRuntimeStateManager stateManager = new ClusterRuntimeStateManager();
        stateManager.initialize("test-cluster", "master", "slave");

        FailoverController failoverController = new FailoverController(registry, null);
        failoverController.setCurrentMasterId("master");
        failoverController.setRuntimeStateManager(stateManager);

        GtidConsistencyInspector inspector = new GtidConsistencyInspector();
        inspector.setMaxAllowedLagSeconds(5);

        DataSourceHealthChecker checker = new DataSourceHealthChecker(registry, failoverController);
        checker.setRuntimeStateManager(stateManager);
        checker.setGtidProtectionEnabled(true);
        checker.setBlockSlaveReadsOnRisk(true);
        checker.setGtidConsistencyInspector(inspector);
        checker.setMasterCheckIntervalSeconds(3600);
        checker.setSlaveCheckIntervalSeconds(3600);
        try {
            checker.startHealthChecksAfterInitialization();
            checker.triggerHealthCheck();
            assertEquals("slave", stateManager.resolveLookupKey(false, true));

            // Simulate slave crash: only 1 health check connection attempt should hit the unreachable slave
            slaveNode.reachable = false;
            slaveNode.connectionAttempts = 0;
            checker.triggerHealthCheck();

            assertEquals("Unreachable slave must only be probed once per check without GTID follow-up probes",
                    1, slaveNode.connectionAttempts);
            assertFalse(slave.isAvailable());
            assertTrue(stateManager.current().isSlaveReadsBlocked());
            assertEquals("master", stateManager.resolveLookupKey(false, true));

            // Simulate NORMAL status replay or master-only refresh while slave is still down
            stateManager.replayStatusMessage("NORMAL");
            assertTrue("NORMAL status replay must not clear slave-down read fallback",
                    stateManager.current().isSlaveReadsBlocked());
            assertEquals("master", stateManager.resolveLookupKey(false, true));

            //Even if activeReadNodeId was set to master with slaveReadsBlocked=false, recovery must still restore slave reads
            stateManager.markMasterActive("master", "master", "simulated_master_only_refresh");
            assertEquals("master", stateManager.resolveLookupKey(false, true));

            // Simulate slave coming back online
            slaveNode.reachable = true;
            checker.triggerHealthCheck();

            assertTrue(slave.isAvailable());
            assertFalse(stateManager.current().isSlaveReadsBlocked());
            assertEquals("slave", stateManager.current().getActiveReadNodeId());
            assertEquals("slave", stateManager.resolveLookupKey(false, true));
        } finally {
            checker.stopHealthChecks();
        }
    }

    @Test
    public void routingDataSourceImmediatelyFallsBackToMasterWhenSlaveConnectionFailsBeforeHealthCheck() throws Exception {
        SimulatedMySqlNode masterNode = new SimulatedMySqlNode(false, false, false, false);
        SimulatedMySqlNode slaveNode = new SimulatedMySqlNode(true, true, true, false);

        DataSourceRegistry registry = new DataSourceRegistry();
        DataSourceWrapper master = wrap("master", "jdbc:mysql://192.168.4.150:3306/dbguardian_test", true, masterNode);
        DataSourceWrapper slave = wrap("slave", "jdbc:mysql://192.168.4.151:3306/dbguardian_test", false, slaveNode);
        registry.registerMaster("master", master);
        registry.registerSlave("slave", slave);

        ClusterRuntimeStateManager stateManager = new ClusterRuntimeStateManager();
        stateManager.initialize("test-cluster", "master", "slave");

        FailoverController failoverController = new FailoverController(registry, null);
        failoverController.setCurrentMasterId("master");
        failoverController.setRuntimeStateManager(stateManager);

        Map<Object, Object> targets = new LinkedHashMap<Object, Object>();
        targets.put(DbGuardianRoutingDataSource.MASTER_KEY, masterNode);
        targets.put(DbGuardianRoutingDataSource.SLAVE_KEY, slaveNode);

        DbGuardianRoutingDataSource routingDataSource = new DbGuardianRoutingDataSource();
        routingDataSource.setRuntimeStateManager(stateManager);
        routingDataSource.setDataSourceRegistry(registry);
        routingDataSource.setFailoverController(failoverController);
        routingDataSource.setMasterDataSource(masterNode);
        routingDataSource.setTargetDataSources(targets);
        routingDataSource.setDefaultTargetDataSource(masterNode);
        routingDataSource.setLenientFallback(false);
        routingDataSource.afterPropertiesSet();

        // Slave goes down right before a read request arrives
        slaveNode.reachable = false;
        masterNode.connectionAttempts = 0;

        RoutingContext readCtx = new RoutingContext();
        readCtx.setOperation("read");
        RoutingContextHolder.set(readCtx);
        try {
            try (Connection conn = routingDataSource.getConnection()) {
                assertTrue(conn.isValid(1));
            }
            assertEquals(1, masterNode.connectionAttempts);
            assertFalse(slave.isAvailable());
            assertTrue(stateManager.current().isSlaveReadsBlocked());
            assertEquals("master", stateManager.resolveLookupKey(false, true));
        } finally {
            RoutingContextHolder.clear();
        }
    }

    @Test
    public void gtidInspectorDistinguishesNormalLagSubsetFromExtraTransactions() {
        GtidConsistencyInspector inspector = new GtidConsistencyInspector();
        assertTrue(inspector.detectExtraTransactions(
                "3e11fa47-71ca-11e1-9e33-c80aa9429562:1-10",
                "3e11fa47-71ca-11e1-9e33-c80aa9429562:1-8").isEmpty());
        assertFalse(inspector.detectExtraTransactions(
                "3e11fa47-71ca-11e1-9e33-c80aa9429562:1-10",
                "3e11fa47-71ca-11e1-9e33-c80aa9429562:1-12").isEmpty());
        assertFalse(inspector.detectExtraTransactions(
                "uuid-master:1-10",
                "uuid-master:1-10,uuid-slave-extra:1-2").isEmpty());
    }

    private static DataSourceWrapper wrap(String id, String url, boolean isMaster, SimulatedMySqlNode node) {
        return new DataSourceWrapper(id, url, "root", "secret", MysqlDatabaseDialect.DRIVER_CLASS_NAME, 100, 100, isMaster, node);
    }

    private static final class SimulatedMySqlNode implements DataSource {
        private final boolean hasReplicaChannel;
        private boolean reachable = true;
        private int connectionAttempts;
        private boolean readOnly;
        private boolean superReadOnly;
        private final boolean rejectReadOnlyChange;
        private final List<String> executedStatements = new ArrayList<String>();

        private SimulatedMySqlNode(boolean hasReplicaChannel, boolean readOnly, boolean superReadOnly, boolean rejectReadOnlyChange) {
            this.hasReplicaChannel = hasReplicaChannel;
            this.readOnly = readOnly;
            this.superReadOnly = superReadOnly;
            this.rejectReadOnlyChange = rejectReadOnlyChange;
        }

        @Override
        public Connection getConnection() throws SQLException {
            connectionAttempts++;
            if (!reachable) {
                throw new SQLException("Communications link failure", "08S01", 0);
            }
            return (Connection) Proxy.newProxyInstance(
                    Connection.class.getClassLoader(),
                    new Class<?>[]{Connection.class},
                    new InvocationHandler() {
                        @Override
                        public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
                            String name = method.getName();
                            if ("isValid".equals(name)) {
                                return Boolean.TRUE;
                            }
                            if ("createStatement".equals(name)) {
                                return createStatementProxy();
                            }
                            if ("close".equals(name)) {
                                return null;
                            }
                            if ("isClosed".equals(name)) {
                                return Boolean.FALSE;
                            }
                            return defaultReturn(method.getReturnType());
                        }
                    });
        }

        private Statement createStatementProxy() {
            return (Statement) Proxy.newProxyInstance(
                    Statement.class.getClassLoader(),
                    new Class<?>[]{Statement.class},
                    new InvocationHandler() {
                        @Override
                        public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
                            String name = method.getName();
                            if ("executeQuery".equals(name)) {
                                String sql = (String) args[0];
                                if (MysqlDatabaseDialect.SHOW_SLAVE_STATUS_SQL.equalsIgnoreCase(sql)) {
                                    return createReplicaStatusResultSet(hasReplicaChannel);
                                }
                                if (MysqlDatabaseDialect.GLOBAL_READ_ONLY_STATUS_SQL.equalsIgnoreCase(sql)) {
                                    return createBooleanResultSet(readOnly && superReadOnly);
                                }
                                return createEmptyResultSet();
                            }
                            if ("execute".equals(name)) {
                                String sql = (String) args[0];
                                executedStatements.add(sql);
                                if (MysqlDatabaseDialect.ENABLE_READ_ONLY_SQL.equalsIgnoreCase(sql)) {
                                    if (rejectReadOnlyChange) {
                                        throw new SQLException("Access denied; need SYSTEM_VARIABLES_ADMIN", "42000", 1227);
                                    }
                                    readOnly = true;
                                } else if (MysqlDatabaseDialect.ENABLE_SUPER_READ_ONLY_SQL.equalsIgnoreCase(sql)) {
                                    if (rejectReadOnlyChange) {
                                        throw new SQLException("Access denied; need SYSTEM_VARIABLES_ADMIN", "42000", 1227);
                                    }
                                    superReadOnly = true;
                                } else if (MysqlDatabaseDialect.DISABLE_SUPER_READ_ONLY_SQL.equalsIgnoreCase(sql)) {
                                    superReadOnly = false;
                                } else if (MysqlDatabaseDialect.DISABLE_READ_ONLY_SQL.equalsIgnoreCase(sql)) {
                                    readOnly = false;
                                    superReadOnly = false;
                                }
                                return Boolean.TRUE;
                            }
                            if ("close".equals(name)) {
                                return null;
                            }
                            return defaultReturn(method.getReturnType());
                        }
                    });
        }

        private static ResultSet createReplicaStatusResultSet(final boolean hasRow) {
            final boolean[] seen = new boolean[]{false};
            return (ResultSet) Proxy.newProxyInstance(
                    ResultSet.class.getClassLoader(),
                    new Class<?>[]{ResultSet.class},
                    new InvocationHandler() {
                        @Override
                        public Object invoke(Object proxy, Method method, Object[] args) {
                            String name = method.getName();
                            if ("next".equals(name)) {
                                if (!hasRow || seen[0]) {
                                    return Boolean.FALSE;
                                }
                                seen[0] = true;
                                return Boolean.TRUE;
                            }
                            if ("getString".equals(name)) {
                                String col = String.valueOf(args[0]);
                                if ("Slave_IO_Running".equalsIgnoreCase(col) || "Slave_SQL_Running".equalsIgnoreCase(col)) {
                                    return "Yes";
                                }
                                if ("Seconds_Behind_Master".equalsIgnoreCase(col)) {
                                    return "0";
                                }
                                return "";
                            }
                            return defaultReturn(method.getReturnType());
                        }
                    });
        }

        private static ResultSet createBooleanResultSet(final boolean val) {
            final boolean[] seen = new boolean[]{false};
            return (ResultSet) Proxy.newProxyInstance(
                    ResultSet.class.getClassLoader(),
                    new Class<?>[]{ResultSet.class},
                    new InvocationHandler() {
                        @Override
                        public Object invoke(Object proxy, Method method, Object[] args) {
                            String name = method.getName();
                            if ("next".equals(name)) {
                                if (seen[0]) {
                                    return Boolean.FALSE;
                                }
                                seen[0] = true;
                                return Boolean.TRUE;
                            }
                            if ("getBoolean".equals(name)) {
                                return Boolean.valueOf(val);
                            }
                            if ("wasNull".equals(name)) {
                                return Boolean.FALSE;
                            }
                            return defaultReturn(method.getReturnType());
                        }
                    });
        }

        private static ResultSet createEmptyResultSet() {
            return createReplicaStatusResultSet(false);
        }

        private static Object defaultReturn(Class<?> type) {
            if (type == boolean.class) {
                return Boolean.FALSE;
            }
            if (type == int.class) {
                return Integer.valueOf(0);
            }
            if (type == long.class) {
                return Long.valueOf(0L);
            }
            return null;
        }

        @Override
        public Connection getConnection(String username, String password) throws SQLException {
            return getConnection();
        }

        @Override
        public <T> T unwrap(Class<T> iface) throws SQLException {
            throw new SQLException("unsupported");
        }

        @Override
        public boolean isWrapperFor(Class<?> iface) {
            return false;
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
    }
}
