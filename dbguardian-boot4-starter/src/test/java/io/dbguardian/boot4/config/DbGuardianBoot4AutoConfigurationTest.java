package io.dbguardian.boot4.config;

import io.dbguardian.core.CapabilityRegistry;
import io.dbguardian.core.FailoverOrchestrator;
import io.dbguardian.core.GtidConsistencyInspector;
import io.dbguardian.core.ReplicationRecoveryCoordinator;
import io.dbguardian.core.RoutingEngine;
import io.dbguardian.core.TopologyRegistry;
import io.dbguardian.core.registry.DataSourceRegistry;
import io.dbguardian.runtime.ClusterStatus;
import io.dbguardian.spring.DbGuardianRoutingDataSource;
import io.dbguardian.spring.aspect.JpaDataSourceAdvisor;
import io.dbguardian.spring.aspect.MyBatisDataSourceAdvisor;
import io.dbguardian.spring.aspect.MyBatisPlusDataSourceAdvisor;
import io.dbguardian.spring.aspect.SpringJdbcDataSourceAdvisor;
import io.dbguardian.spring.coordination.DatasourceCoordinationService;
import io.dbguardian.spring.coordination.DatasourceStatusListener;
import io.dbguardian.spring.failover.DataSourceHealthChecker;
import io.dbguardian.spring.failover.FailoverController;
import io.dbguardian.spring.runtime.ClusterRuntimeStateManager;
import io.dbguardian.support.DbGuardianImportSelector;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.aop.AopAutoConfiguration;
import org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration;
import org.springframework.boot.jdbc.autoconfigure.DataSourceTransactionManagerAutoConfiguration;
import org.springframework.boot.jdbc.autoconfigure.JdbcTemplateAutoConfiguration;
import org.springframework.boot.test.context.FilteredClassLoader;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.core.type.AnnotationMetadata;
import org.springframework.data.redis.connection.DefaultMessage;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;

import javax.sql.DataSource;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DbGuardianBoot4AutoConfigurationTest {

    private final ApplicationContextRunner contextRunner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(
                    AopAutoConfiguration.class,
                    DbGuardianBoot4AutoConfiguration.class,
                    DataSourceAutoConfiguration.class,
                    DataSourceTransactionManagerAutoConfiguration.class,
                    JdbcTemplateAutoConfiguration.class
            ));

    @Test
    void shouldAutoConfigureCoreBeansDialectsAndReadWriteSplittingOnBoot4() {
        String suffix = UUID.randomUUID().toString().replace("-", "");
        String masterUrl = "jdbc:h2:mem:master_" + suffix + ";DB_CLOSE_DELAY=-1";
        String slaveUrl = "jdbc:h2:mem:slave_" + suffix + ";DB_CLOSE_DELAY=-1";

        contextRunner
                .withPropertyValues(
                        "spring.datasource.master.url=" + masterUrl,
                        "spring.datasource.master.username=sa",
                        "spring.datasource.master.password=",
                        "spring.datasource.master.driver-class-name=org.h2.Driver",
                        "spring.datasource.slave.url=" + slaveUrl,
                        "spring.datasource.slave.username=sa",
                        "spring.datasource.slave.password=",
                        "spring.datasource.slave.driver-class-name=org.h2.Driver",
                        "spring.datasource.runtime.periodic-health-check-enabled=false",
                        "spring.datasource.gtid-protection.enabled=true",
                        "spring.datasource.gtid-protection.max-allowed-lag-seconds=5",
                        "spring.datasource.recovery.postgresql.enabled=true",
                        "spring.datasource.recovery.postgresql.keep-promoted-primary=true",
                        "spring.datasource.recovery.postgresql.data-directory=/var/lib/postgresql/data",
                        "dbguardian.cluster-id=boot4-cluster"
                )
                .run(context -> {
                    assertNotNull(context.getBean(CapabilityRegistry.class));
                    assertNotNull(context.getBean(TopologyRegistry.class));
                    assertNotNull(context.getBean(ClusterRuntimeStateManager.class));
                    assertNotNull(context.getBean(ReplicationRecoveryCoordinator.class));
                    assertNotNull(context.getBean(GtidConsistencyInspector.class));
                    assertNotNull(context.getBean(DataSourceRegistry.class));
                    assertNotNull(context.getBean(RoutingEngine.class));
                    assertNotNull(context.getBean(FailoverOrchestrator.class));
                    assertNotNull(context.getBean(FailoverController.class));
                    assertNotNull(context.getBean(DataSourceHealthChecker.class));
                    assertNotNull(context.getBean(DbGuardianRuntimeOrchestrator.class));
                    assertNotNull(context.getBean(SpringJdbcDataSourceAdvisor.class));
                    assertFalse(context.containsBean("mybatisPlusDataSourceAdvisor"));
                    assertFalse(context.containsBean("mybatisDataSourceAdvisor"));
                    assertFalse(context.containsBean("jpaDataSourceAdvisor"));
                    assertNotNull(context.getBean(DataSourceTransactionManager.class));

                    // Verify full properties binding (dbguardian.* & spring.datasource.*)
                    DbGuardianProperties dbGuardianProps = context.getBean(DbGuardianProperties.class);
                    assertEquals("boot4-cluster", dbGuardianProps.getClusterId());
                    SpringDataSourceProperties dsProps = context.getBean(SpringDataSourceProperties.class);
                    assertTrue(dsProps.getGtidProtection().isEnabled());
                    assertEquals(5L, dsProps.getGtidProtection().getMaxAllowedLagSeconds());
                    assertTrue(dsProps.getRecovery().getPostgresql().isEnabled());
                    assertEquals("/var/lib/postgresql/data", dsProps.getRecovery().getPostgresql().getDataDirectory());
                    assertInstanceOf(DbGuardianRoutingDataSource.class, context.getBean("dataSource", DataSource.class));
                    assertInstanceOf(Boot4DatasourceCoordinationService.class, context.getBean(DatasourceCoordinationService.class));
                    assertNotNull(context.getBean(RedisMessageListenerContainer.class));
                    assertNotNull(context.getBean(DatasourceStatusListener.class));

                    // Verify all 3 database dialects are discovered via ServiceLoader
                    CapabilityRegistry capabilityRegistry = context.getBean(CapabilityRegistry.class);
                    List<String> dialectTypes = capabilityRegistry.getDatabaseDialects().stream()
                            .map(d -> d.getDatabaseType().toLowerCase())
                            .toList();
                    assertTrue(dialectTypes.contains("mysql"));
                    assertTrue(dialectTypes.contains("mariadb"));
                    assertTrue(dialectTypes.contains("postgresql"));

                    // Prepare distinct marker rows in master and slave H2 instances
                    DataSource masterDs = context.getBean("dbguardianMasterDataSource", DataSource.class);
                    DataSource slaveDs = context.getBean("dbguardianSlaveDataSource", DataSource.class);
                    initMarkerTable(masterDs, "MASTER_NODE");
                    initMarkerTable(slaveDs, "SLAVE_NODE");

                    ClusterRuntimeStateManager stateManager = context.getBean(ClusterRuntimeStateManager.class);
                    stateManager.markMasterActive("master", "slave", "test_master_slave_ready");

                    JdbcTemplate jdbcTemplate = context.getBean(JdbcTemplate.class);

                    // Read query should route to slave via SpringJdbcDataSourceAdvisor + AspectJ
                    String readNode = jdbcTemplate.queryForObject("SELECT node_name FROM routing_probe WHERE id = 1", String.class);
                    assertEquals("SLAVE_NODE", readNode);

                    // Write update should route to master
                    jdbcTemplate.update("UPDATE routing_probe SET node_name = 'MASTER_UPDATED' WHERE id = 1");
                    assertEquals("MASTER_UPDATED", queryDirectly(masterDs));
                    assertEquals("SLAVE_NODE", queryDirectly(slaveDs));

                    // Blocking slave reads (e.g. GTID lag protection) should route reads to master
                    stateManager.markSlaveReadsFallbackToMaster("master", "test_gtid_lag_risk");
                    String blockedReadNode = jdbcTemplate.queryForObject("SELECT node_name FROM routing_probe WHERE id = 1", String.class);
                    assertEquals("MASTER_UPDATED", blockedReadNode);

                    // Promoting slave should route both writes and reads to slave
                    stateManager.markSlavePromoted("slave", "master", "test_failover");
                    jdbcTemplate.update("UPDATE routing_probe SET node_name = 'SLAVE_PROMOTED_WRITE' WHERE id = 1");
                    assertEquals("SLAVE_PROMOTED_WRITE", queryDirectly(slaveDs));
                    assertEquals("MASTER_UPDATED", queryDirectly(masterDs));
                    String promotedReadNode = jdbcTemplate.queryForObject("SELECT node_name FROM routing_probe WHERE id = 1", String.class);
                    assertEquals("SLAVE_PROMOTED_WRITE", promotedReadNode);
                });
    }

    @Test
    void shouldStartCleanlyWithoutRedisOnClasspath() {
        String suffix = UUID.randomUUID().toString().replace("-", "");
        String masterUrl = "jdbc:h2:mem:noredis_" + suffix + ";DB_CLOSE_DELAY=-1";

        contextRunner
                .withClassLoader(new FilteredClassLoader("org.springframework.data.redis"))
                .withPropertyValues(
                        "spring.datasource.master.url=" + masterUrl,
                        "spring.datasource.master.username=sa",
                        "spring.datasource.master.password=",
                        "spring.datasource.master.driver-class-name=org.h2.Driver",
                        "spring.datasource.runtime.periodic-health-check-enabled=false"
                )
                .run(context -> {
                    assertNotNull(context.getBean("dataSource", DataSource.class));
                    assertNotNull(context.getBean(FailoverController.class));
                    assertNotNull(context.getBean(DbGuardianRuntimeOrchestrator.class));
                    assertFalse(context.containsBean("datasourceCoordinationService"));
                    assertFalse(context.containsBean("redisMessageListenerContainer"));
                    assertFalse(context.containsBean("datasourceStatusListener"));
                });
    }

    @Test
    void shouldSupportSpringDataRedis4ConvertAndSendAndStatusReplay() {
        Map<Object, Object> kvStore = new HashMap<>();
        List<String> publishedMessages = new ArrayList<>();

        @SuppressWarnings("unchecked")
        ValueOperations<String, Object> valueOps = (ValueOperations<String, Object>) Proxy.newProxyInstance(
                ValueOperations.class.getClassLoader(),
                new Class<?>[]{ValueOperations.class},
                (proxy, method, args) -> {
                    if ("set".equals(method.getName()) && args != null && args.length >= 2) {
                        kvStore.put(args[0], args[1]);
                        return null;
                    }
                    if ("get".equals(method.getName()) && args != null && args.length == 1) {
                        return kvStore.get(args[0]);
                    }
                    if ("setIfAbsent".equals(method.getName()) && args != null && args.length >= 2) {
                        return kvStore.putIfAbsent(args[0], args[1]) == null;
                    }
                    return null;
                }
        );

        RedisTemplate<String, Object> stubRedisTemplate = new RedisTemplate<>() {
            @Override
            public ValueOperations<String, Object> opsForValue() {
                return valueOps;
            }

            @Override
            public Long convertAndSend(String channel, Object message) {
                publishedMessages.add(channel + "=" + message);
                return 1L;
            }

            @Override
            public Boolean delete(String key) {
                return kvStore.remove(key) != null;
            }
        };

        Boot4DatasourceCoordinationService service = new Boot4DatasourceCoordinationService();
        service.setRedisTemplate(stubRedisTemplate);
        service.setApplicationName("boot4-test-app");
        service.initialize();

        assertEquals(DatasourceCoordinationService.STATUS_NORMAL, service.getMasterStatus());
        assertTrue(service.tryAcquireFailoverLock(30));
        service.broadcastFailoverEvent("master", "slave");
        service.broadcastRecoveryStage("CATCHING_UP_ORIGINAL_MASTER", "slave", "master", "catchup");
        service.broadcastFailbackCompleted("master", "slave");
        service.broadcastSlaveStatus("slave", true);
        service.releaseFailoverLock();

        assertEquals(5, publishedMessages.size());
        assertTrue(publishedMessages.get(0).endsWith("=NORMAL"));
        assertTrue(publishedMessages.get(1).endsWith("=FAILOVER:master:slave"));
        assertTrue(publishedMessages.get(2).endsWith("=RECOVERY_STAGE:CATCHING_UP_ORIGINAL_MASTER:slave:master:catchup"));
        assertTrue(publishedMessages.get(3).endsWith("=FAILBACK:master:slave"));
        assertTrue(publishedMessages.get(4).endsWith("=SLAVE_STATUS:slave:true"));

        ClusterRuntimeStateManager stateManager = new ClusterRuntimeStateManager();
        stateManager.initialize("boot4-cluster", "master", "slave");
        DatasourceStatusListener listener = new DatasourceStatusListener();
        listener.setRuntimeStateManager(stateManager);

        listener.onMessage(new DefaultMessage(
                DatasourceStatusListener.STATUS_CHANNEL.getBytes(StandardCharsets.UTF_8),
                "\"SLAVE_PROMOTED\"".getBytes(StandardCharsets.UTF_8)
        ), null);
        assertEquals(ClusterStatus.SLAVE_PROMOTED, stateManager.current().getStatus());
    }

    @Test
    void shouldSupportDegradedStartupWhenDatabasesUnavailable() {
        contextRunner
                .withPropertyValues(
                        "spring.datasource.allow-degraded-startup=true",
                        "spring.datasource.master.url=jdbc:h2:tcp://127.0.0.1:1/nonexistent_master",
                        "spring.datasource.master.username=sa",
                        "spring.datasource.master.password=",
                        "spring.datasource.master.driver-class-name=org.h2.Driver",
                        "spring.datasource.master.hikari.connection-timeout=500",
                        "spring.datasource.runtime.periodic-health-check-enabled=false"
                )
                .run(context -> {
                    ClusterRuntimeStateManager stateManager = context.getBean(ClusterRuntimeStateManager.class);
                    assertEquals(ClusterStatus.DEGRADED, stateManager.current().getStatus());
                });
    }

    @Test
    void shouldRegisterRedisMessageListenerContainerWhenConnectionFactoryPresent() {
        String suffix = UUID.randomUUID().toString().replace("-", "");
        String masterUrl = "jdbc:h2:mem:withredis_" + suffix + ";DB_CLOSE_DELAY=-1";
        RedisConnectionFactory connectionFactory = (RedisConnectionFactory) Proxy.newProxyInstance(
                RedisConnectionFactory.class.getClassLoader(),
                new Class<?>[]{RedisConnectionFactory.class},
                (proxy, method, args) -> null
        );

        contextRunner
                .withBean(RedisConnectionFactory.class, () -> connectionFactory)
                .withPropertyValues(
                        "spring.datasource.master.url=" + masterUrl,
                        "spring.datasource.master.username=sa",
                        "spring.datasource.master.password=",
                        "spring.datasource.master.driver-class-name=org.h2.Driver",
                        "spring.datasource.runtime.periodic-health-check-enabled=false"
                )
                .run(context -> {
                    RedisMessageListenerContainer container = context.getBean(RedisMessageListenerContainer.class);
                    assertNotNull(container);
                    assertFalse(container.isAutoStartup());
                    assertNotNull(context.getBean(DatasourceStatusListener.class));
                });
    }

    @Test
    void shouldSelectBoot4AutoConfigurationViaImportSelector() {
        DbGuardianImportSelector selector = new DbGuardianImportSelector();
        String[] imports = selector.selectImports(AnnotationMetadata.introspect(DbGuardianBoot4AutoConfigurationTest.class));
        assertArrayEquals(
                new String[]{"io.dbguardian.boot4.config.DbGuardianBoot4AutoConfiguration"},
                imports
        );
    }

    private void initMarkerTable(DataSource dataSource, String nodeName) throws Exception {
        try (Connection connection = dataSource.getConnection();
             Statement statement = connection.createStatement()) {
            statement.execute("CREATE TABLE IF NOT EXISTS routing_probe (id INT PRIMARY KEY, node_name VARCHAR(64))");
            statement.execute("DELETE FROM routing_probe");
            statement.execute("INSERT INTO routing_probe (id, node_name) VALUES (1, '" + nodeName + "')");
        }
    }

    private String queryDirectly(DataSource dataSource) throws Exception {
        try (Connection connection = dataSource.getConnection();
             Statement statement = connection.createStatement();
             var rs = statement.executeQuery("SELECT node_name FROM routing_probe WHERE id = 1")) {
            assertTrue(rs.next());
            return rs.getString(1);
        }
    }
}
