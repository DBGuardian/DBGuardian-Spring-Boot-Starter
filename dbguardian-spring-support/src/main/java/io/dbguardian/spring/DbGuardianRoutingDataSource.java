package io.dbguardian.spring;

import com.zaxxer.hikari.HikariDataSource;
import io.dbguardian.core.registry.DataSourceRegistry;
import io.dbguardian.model.RoutingContext;
import io.dbguardian.runtime.ClusterRuntimeState;
import io.dbguardian.runtime.ClusterStatus;
import io.dbguardian.spring.failover.FailoverController;
import io.dbguardian.spring.runtime.ClusterRuntimeStateManager;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.datasource.lookup.AbstractRoutingDataSource;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.Map;

public class DbGuardianRoutingDataSource extends AbstractRoutingDataSource {

    private static final Logger log = LoggerFactory.getLogger(DbGuardianRoutingDataSource.class);

    public static final String MASTER_KEY = "master";
    public static final String SLAVE_KEY = "slave";

    private ClusterRuntimeStateManager runtimeStateManager;
    private DataSourceRegistry dataSourceRegistry;
    private FailoverController failoverController;
    private DataSource masterDataSource;

    public void setRuntimeStateManager(ClusterRuntimeStateManager runtimeStateManager) {
        this.runtimeStateManager = runtimeStateManager;
    }

    public void setDataSourceRegistry(DataSourceRegistry dataSourceRegistry) {
        this.dataSourceRegistry = dataSourceRegistry;
    }

    public void setFailoverController(FailoverController failoverController) {
        this.failoverController = failoverController;
    }

    public void setMasterDataSource(DataSource masterDataSource) {
        this.masterDataSource = masterDataSource;
    }

    @Override
    public Connection getConnection() throws SQLException {
        Object lookupKey = determineCurrentLookupKey();
        DataSource targetDataSource = determineTargetDataSource();
        try {
            return targetDataSource.getConnection();
        } catch (SQLException ex) {
            DataSource fallbackDataSource = handleSlaveReadConnectionFailure(lookupKey, targetDataSource);
            if (fallbackDataSource != null) {
                return fallbackDataSource.getConnection();
            }
            throw ex;
        }
    }

    @Override
    public Connection getConnection(String username, String password) throws SQLException {
        Object lookupKey = determineCurrentLookupKey();
        DataSource targetDataSource = determineTargetDataSource();
        try {
            return targetDataSource.getConnection(username, password);
        } catch (SQLException ex) {
            DataSource fallbackDataSource = handleSlaveReadConnectionFailure(lookupKey, targetDataSource);
            if (fallbackDataSource != null) {
                return fallbackDataSource.getConnection(username, password);
            }
            throw ex;
        }
    }

    @Override
    protected Object determineCurrentLookupKey() {
        RoutingContext context = RoutingContextHolder.get();
        if (runtimeStateManager != null) {
            if (context == null) {
                return runtimeStateManager.resolveLookupKey(true, false);
            }
            boolean readOperation = context.getOperation() != null && "read".equalsIgnoreCase(context.getOperation());
            return runtimeStateManager.resolveLookupKey(context.isForceMaster(), readOperation);
        }
        if (context == null || context.isForceMaster()) {
            return MASTER_KEY;
        }
        boolean readOperation = context.getOperation() != null && "read".equalsIgnoreCase(context.getOperation());
        return readOperation ? SLAVE_KEY : MASTER_KEY;
    }

    private DataSource handleSlaveReadConnectionFailure(Object lookupKey, DataSource failedDataSource) {
        if (!SLAVE_KEY.equals(lookupKey) || !canFallbackSlaveReadToMaster()) {
            return null;
        }
        DataSource fallback = resolveMasterFallbackDataSource();
        if (fallback == null || fallback == failedDataSource) {
            return null;
        }
        evictIdleConnections(failedDataSource);
        boolean shouldLog = runtimeStateManager == null || !runtimeStateManager.current().isSlaveReadsBlocked();
        if (failoverController != null) {
            failoverController.handleSlaveFailure(SLAVE_KEY);
        } else {
            if (dataSourceRegistry != null) {
                dataSourceRegistry.updateSlaveAvailability(SLAVE_KEY, false);
            }
            if (runtimeStateManager != null) {
                String activeMasterId = runtimeStateManager.current().getActiveMasterId();
                runtimeStateManager.updateSlaveStatus(SLAVE_KEY, false, false, 0L, "slave_connection_failed");
                runtimeStateManager.markSlaveReadsFallbackToMaster(
                        activeMasterId != null ? activeMasterId : MASTER_KEY,
                        "slave_connection_failed");
            }
        }
        if (shouldLog) {
            log.info("从库 {} 不可用，读请求已自动切换至主库", SLAVE_KEY);
        }
        return fallback;
    }

    private boolean canFallbackSlaveReadToMaster() {
        if (runtimeStateManager != null) {
            ClusterRuntimeState state = runtimeStateManager.current();
            return state != null
                    && ClusterStatus.MASTER_ACTIVE.equals(state.getStatus())
                    && !SLAVE_KEY.equals(state.getActiveMasterId());
        }
        RoutingContext context = RoutingContextHolder.get();
        return context != null
                && !context.isForceMaster()
                && "read".equalsIgnoreCase(context.getOperation());
    }

    private DataSource resolveMasterFallbackDataSource() {
        if (masterDataSource != null) {
            return masterDataSource;
        }
        try {
            Map<Object, DataSource> resolved = getResolvedDataSources();
            if (resolved != null) {
                return resolved.get(MASTER_KEY);
            }
        } catch (RuntimeException ignored) {
        }
        return null;
    }

    private void evictIdleConnections(DataSource dataSource) {
        if (dataSource instanceof HikariDataSource) {
            HikariDataSource hikari = (HikariDataSource) dataSource;
            if (hikari.getHikariPoolMXBean() != null) {
                try {
                    hikari.getHikariPoolMXBean().softEvictConnections();
                } catch (RuntimeException ignored) {
                }
            }
        }
    }
}
