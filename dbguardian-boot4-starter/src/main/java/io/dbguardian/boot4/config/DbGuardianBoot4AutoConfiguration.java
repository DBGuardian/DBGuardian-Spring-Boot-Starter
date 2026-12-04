package io.dbguardian.boot4.config;

import com.zaxxer.hikari.HikariDataSource;
import io.dbguardian.core.CapabilityRegistry;
import io.dbguardian.core.FailoverOrchestrator;
import io.dbguardian.core.GtidConsistencyInspector;
import io.dbguardian.core.ReplicationRecoveryCoordinator;
import io.dbguardian.core.RoutingEngine;
import io.dbguardian.core.TopologyRegistry;
import io.dbguardian.core.datasource.DataSourceWrapper;
import io.dbguardian.core.recovery.DatabaseRecoverySettings;
import io.dbguardian.core.registry.DataSourceRegistry;
import io.dbguardian.core.routing.DefaultRoutingPolicy;
import io.dbguardian.spi.DatabaseDialect;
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
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.core.env.Environment;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.scheduling.annotation.EnableScheduling;

import javax.sql.DataSource;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.ServiceLoader;

@AutoConfiguration(
        beforeName = {
                "org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration",
                "org.springframework.boot.jdbc.autoconfigure.DataSourceTransactionManagerAutoConfiguration",
                "org.springframework.boot.jdbc.autoconfigure.JdbcTemplateAutoConfiguration",
                "org.springframework.boot.jdbc.autoconfigure.JdbcClientAutoConfiguration",
                "org.springframework.boot.hibernate.autoconfigure.HibernateJpaAutoConfiguration",
                "org.springframework.boot.data.jpa.autoconfigure.DataJpaRepositoriesAutoConfiguration",
                "org.springframework.boot.data.redis.autoconfigure.DataRedisAutoConfiguration",
                "com.baomidou.mybatisplus.autoconfigure.MybatisPlusAutoConfiguration",
                "org.mybatis.spring.boot.autoconfigure.MybatisAutoConfiguration"
        }
)
@EnableScheduling
@EnableConfigurationProperties({DbGuardianProperties.class, SpringDataSourceProperties.class})
public class DbGuardianBoot4AutoConfiguration {

    private static final Logger log = LoggerFactory.getLogger(DbGuardianBoot4AutoConfiguration.class);

    @Bean
    @ConditionalOnMissingBean
    public CapabilityRegistry capabilityRegistry() {
        CapabilityRegistry registry = new CapabilityRegistry();
        for (DatabaseDialect dialect : ServiceLoader.load(DatabaseDialect.class)) {
            registry.registerDatabaseDialect(dialect);
            log.info("DBGuardian 数据库方言已加载: {}", dialect.getDatabaseType());
        }
        registry.registerRoutingPolicy(new DefaultRoutingPolicy());
        return registry;
    }

    @Bean
    @ConditionalOnMissingBean
    public TopologyRegistry topologyRegistry(DbGuardianProperties properties) {
        TopologyRegistry registry = new TopologyRegistry();
        registry.replace(properties.toClusterModel());
        return registry;
    }

    @Bean
    @ConditionalOnMissingBean
    public ClusterRuntimeStateManager clusterRuntimeStateManager() {
        return new ClusterRuntimeStateManager();
    }

    @Bean
    @ConditionalOnMissingBean
    public ReplicationRecoveryCoordinator replicationRecoveryCoordinator() {
        return new ReplicationRecoveryCoordinator();
    }

    @Bean
    @ConditionalOnMissingBean
    public GtidConsistencyInspector gtidConsistencyInspector() {
        return new GtidConsistencyInspector();
    }

    @Bean(name = "dbguardianMasterDataSource")
    @ConditionalOnMissingBean(name = "dbguardianMasterDataSource")
    @ConditionalOnProperty(prefix = "spring.datasource.master", name = "url")
    public DataSource masterDataSource(SpringDataSourceProperties properties) {
        return createDataSource(properties.getMaster(), "dbguardian-master-pool", false);
    }

    @Bean(name = "dbguardianSlaveDataSource")
    @ConditionalOnMissingBean(name = "dbguardianSlaveDataSource")
    @ConditionalOnProperty(prefix = "spring.datasource.slave", name = "url")
    public DataSource slaveDataSource(SpringDataSourceProperties properties) {
        return createDataSource(properties.getSlave(), "dbguardian-slave-pool", false);
    }

    @Bean
    @ConditionalOnMissingBean
    public DataSourceRegistry dataSourceRegistry(
            SpringDataSourceProperties properties,
            @Autowired(required = false) @Qualifier("dbguardianMasterDataSource") DataSource masterDataSource,
            @Autowired(required = false) @Qualifier("dbguardianSlaveDataSource") DataSource slaveDataSource) {
        DataSourceRegistry registry = new DataSourceRegistry();
        if (masterDataSource != null) {
            registry.registerMaster("master", new DataSourceWrapper(
                    "master",
                    properties.getMaster().getUrl(),
                    properties.getMaster().getUsername(),
                    properties.getMaster().getPassword(),
                    properties.getMaster().getDriverClassName(),
                    100,
                    100,
                    true,
                    masterDataSource));
        }
        if (slaveDataSource != null) {
            registry.registerSlave("slave", new DataSourceWrapper(
                    "slave",
                    properties.getSlave().getUrl(),
                    properties.getSlave().getUsername(),
                    properties.getSlave().getPassword(),
                    properties.getSlave().getDriverClassName(),
                    100,
                    100,
                    false,
                    slaveDataSource));
            registry.updateSlaveAvailability("slave", false);
        }
        return registry;
    }

    @Bean(name = "dataSource")
    @Primary
    @ConditionalOnMissingBean(name = "dataSource")
    @ConditionalOnBean(name = "dbguardianMasterDataSource")
    public DataSource routingDataSource(
            @Qualifier("dbguardianMasterDataSource") DataSource masterDataSource,
            @Autowired(required = false) @Qualifier("dbguardianSlaveDataSource") DataSource slaveDataSource,
            ClusterRuntimeStateManager runtimeStateManager,
            @Autowired(required = false) DataSourceRegistry dataSourceRegistry,
            @Autowired(required = false) FailoverController failoverController) {
        Map<Object, Object> targetDataSources = new LinkedHashMap<>();
        targetDataSources.put(DbGuardianRoutingDataSource.MASTER_KEY, masterDataSource);
        targetDataSources.put(DbGuardianRoutingDataSource.SLAVE_KEY, slaveDataSource != null ? slaveDataSource : masterDataSource);

        DbGuardianRoutingDataSource routingDataSource = new DbGuardianRoutingDataSource();
        routingDataSource.setRuntimeStateManager(runtimeStateManager);
        routingDataSource.setDataSourceRegistry(dataSourceRegistry);
        routingDataSource.setFailoverController(failoverController);
        routingDataSource.setMasterDataSource(masterDataSource);
        routingDataSource.setTargetDataSources(targetDataSources);
        routingDataSource.setDefaultTargetDataSource(masterDataSource);
        routingDataSource.setLenientFallback(false);
        routingDataSource.afterPropertiesSet();
        log.info("DBGuardian 读写分离数据源已初始化");
        return routingDataSource;
    }

    @Bean
    @Primary
    @ConditionalOnBean(name = "dataSource")
    @ConditionalOnMissingBean
    @ConditionalOnMissingClass("org.springframework.orm.jpa.JpaTransactionManager")
    public DataSourceTransactionManager dataSourceTransactionManager(@Qualifier("dataSource") DataSource dataSource) {
        return new DataSourceTransactionManager(dataSource);
    }

    @Bean
    @ConditionalOnMissingBean
    public RoutingEngine routingEngine(CapabilityRegistry capabilityRegistry) {
        return new RoutingEngine(capabilityRegistry);
    }

    @Bean
    @ConditionalOnMissingBean
    public FailoverOrchestrator failoverOrchestrator(CapabilityRegistry capabilityRegistry) {
        return new FailoverOrchestrator(capabilityRegistry);
    }

    /**
     * MyBatis-Plus Mapper 拦截切面
     *
     * <p>仅在 classpath 中存在 MyBatis-Plus 时注册</p>
     */
    @Bean
    @ConditionalOnMissingBean
    @ConditionalOnClass(name = "com.baomidou.mybatisplus.core.mapper.BaseMapper")
    public MyBatisPlusDataSourceAdvisor mybatisPlusDataSourceAdvisor() {
        return new MyBatisPlusDataSourceAdvisor();
    }

    /**
     * MyBatis Mapper 拦截切面
     *
     * <p>仅在 classpath 中存在 MyBatis 时注册</p>
     */
    @Bean
    @ConditionalOnMissingBean
    @ConditionalOnClass(name = "org.apache.ibatis.session.SqlSessionFactory")
    public MyBatisDataSourceAdvisor mybatisDataSourceAdvisor() {
        return new MyBatisDataSourceAdvisor();
    }

    /**
     * Spring JDBC 操作拦截切面（覆盖 JdbcTemplate / NamedParameterJdbcTemplate / JdbcClient）
     */
    @Bean
    @ConditionalOnMissingBean
    @ConditionalOnClass(name = "org.springframework.jdbc.core.JdbcOperations")
    public SpringJdbcDataSourceAdvisor springJdbcDataSourceAdvisor() {
        return new SpringJdbcDataSourceAdvisor();
    }

    /**
     * Spring Data JPA Repository 拦截切面
     *
     * <p>仅在 classpath 中存在 Spring Data JPA 时注册</p>
     */
    @Bean
    @ConditionalOnMissingBean
    @ConditionalOnClass(name = "org.springframework.data.jpa.repository.JpaRepository")
    public JpaDataSourceAdvisor jpaDataSourceAdvisor() {
        return new JpaDataSourceAdvisor();
    }

    @Bean
    @ConditionalOnMissingBean
    public FailoverController failoverController(
            DataSourceRegistry dataSourceRegistry,
            SpringDataSourceProperties properties,
            ClusterRuntimeStateManager runtimeStateManager,
            @Autowired(required = false) DatasourceCoordinationService coordinationService) {
        FailoverController controller = new FailoverController(dataSourceRegistry, coordinationService);
        controller.setCurrentMasterId("master");
        controller.setReplicationUser(properties.getReplication().getMasterUser());
        controller.setReplicationPassword(properties.getReplication().getMasterPassword());
        controller.setCatchupTimeoutSeconds(properties.getRecovery().getCatchupTimeoutSeconds());
        controller.setCatchupCheckIntervalSeconds(properties.getRecovery().getCatchupCheckIntervalSeconds());
        controller.setRecoverySettings(buildRecoverySettings(properties.getRecovery().getPostgresql()));
        controller.setRuntimeStateManager(runtimeStateManager);
        return controller;
    }

    @Bean(destroyMethod = "stopHealthChecks")
    @ConditionalOnMissingBean
    public DataSourceHealthChecker dataSourceHealthChecker(
            DataSourceRegistry dataSourceRegistry,
            FailoverController failoverController,
            SpringDataSourceProperties properties,
            ClusterRuntimeStateManager runtimeStateManager,
            GtidConsistencyInspector gtidConsistencyInspector) {
        DataSourceHealthChecker checker = new DataSourceHealthChecker(dataSourceRegistry, failoverController);
        checker.setRuntimeStateManager(runtimeStateManager);
        checker.setGtidConsistencyInspector(gtidConsistencyInspector);
        checker.setMasterCheckIntervalSeconds(properties.getRuntime().getMasterCheckIntervalSeconds());
        checker.setSlaveCheckIntervalSeconds(properties.getRuntime().getSlaveCheckIntervalSeconds());
        checker.setFailoverEnabled(properties.getRuntime().isPeriodicHealthCheckEnabled());
        checker.setGtidProtectionEnabled(properties.getGtidProtection().isEnabled());
        checker.setBlockSlaveReadsOnRisk(properties.getGtidProtection().isBlockSlaveReadsOnRisk());
        checker.setAutoStart(false);
        gtidConsistencyInspector.setMaxAllowedLagSeconds(properties.getGtidProtection().getMaxAllowedLagSeconds());
        return checker;
    }

    @Bean
    @ConditionalOnMissingBean
    public DbGuardianRuntimeOrchestrator dbGuardianRuntimeOrchestrator(
            DbGuardianProperties dbGuardianProperties,
            SpringDataSourceProperties dataSourceProperties,
            TopologyRegistry topologyRegistry,
            FailoverOrchestrator failoverOrchestrator,
            DataSourceRegistry dataSourceRegistry,
            ClusterRuntimeStateManager runtimeStateManager,
            DataSourceHealthChecker dataSourceHealthChecker,
            FailoverController failoverController,
            ReplicationRecoveryCoordinator replicationRecoveryCoordinator,
            @Autowired(required = false) DatasourceCoordinationService coordinationService) {
        return new DbGuardianRuntimeOrchestrator(
                dbGuardianProperties,
                dataSourceProperties,
                topologyRegistry,
                failoverOrchestrator,
                dataSourceRegistry,
                runtimeStateManager,
                dataSourceHealthChecker,
                failoverController,
                replicationRecoveryCoordinator,
                coordinationService);
    }

    @PostConstruct
    public void logAutoConfigurationLoaded() {
        log.info("DBGuardian Boot4 自动配置已加载");
    }

    /**
     * Redis 分布式协调与状态广播装配。
     *
     * <p>仅在 classpath 存在 Spring Data Redis 时生效，避免未引入 Redis 依赖的单实例应用启动异常。</p>
     */
    @Configuration(proxyBeanMethods = false)
    @ConditionalOnClass(name = {
            "org.springframework.data.redis.connection.RedisConnectionFactory",
            "org.springframework.data.redis.core.RedisTemplate",
            "org.springframework.data.redis.listener.RedisMessageListenerContainer"
    })
    static class RedisCoordinationConfiguration {

        @Bean
        @ConditionalOnMissingBean
        public DatasourceCoordinationService datasourceCoordinationService(
                @Autowired(required = false) RedisTemplate<String, Object> redisTemplate,
                @Autowired(required = false) Environment environment) {
            DatasourceCoordinationService service = new Boot4DatasourceCoordinationService();
            if (redisTemplate != null) {
                service.setRedisTemplate(redisTemplate);
            }
            if (environment != null) {
                service.setApplicationName(environment.getProperty("spring.application.name", "dbguardian"));
            }
            service.initialize();
            return service;
        }

        @Bean(name = "redisMessageListenerContainer")
        @ConditionalOnMissingBean(name = "redisMessageListenerContainer")
        public RedisMessageListenerContainer redisMessageListenerContainer(
                @Autowired(required = false) RedisConnectionFactory redisConnectionFactory) {
            RedisMessageListenerContainer container = new RedisMessageListenerContainer() {
                @Override
                public boolean isAutoStartup() {
                    return false;
                }

                @Override
                public void afterPropertiesSet() {
                    if (getConnectionFactory() != null) {
                        super.afterPropertiesSet();
                    }
                }

                @Override
                public void start() {
                    if (getConnectionFactory() == null) {
                        return;
                    }
                    try {
                        super.start();
                    } catch (Exception ex) {
                        log.warn("Redis 消息监听容器启动失败，降级为单机模式: {}", ex.getMessage());
                    }
                }
            };
            container.setAutoStartup(false);
            if (redisConnectionFactory != null) {
                container.setConnectionFactory(redisConnectionFactory);
                log.info("Redis 消息监听容器已初始化");
            }
            return container;
        }

        @Bean
        @ConditionalOnMissingBean
        public DatasourceStatusListener datasourceStatusListener(
                @Autowired(required = false) RedisMessageListenerContainer redisMessageListenerContainer,
                @Autowired(required = false) DatasourceCoordinationService datasourceCoordinationService,
                ClusterRuntimeStateManager runtimeStateManager) {
            DatasourceStatusListener listener = new DatasourceStatusListener();
            if (redisMessageListenerContainer != null) {
                listener.setContainer(redisMessageListenerContainer);
            }
            if (datasourceCoordinationService != null) {
                listener.setCoordinationService(datasourceCoordinationService);
            }
            listener.setRuntimeStateManager(runtimeStateManager);
            listener.subscribe();
            return listener;
        }
    }

    private DatabaseRecoverySettings buildRecoverySettings(SpringDataSourceProperties.PostgreSqlRecoveryProperties properties) {
        DatabaseRecoverySettings settings = new DatabaseRecoverySettings();
        if (properties == null) {
            return settings;
        }
        settings.setEnabled(properties.isEnabled());
        settings.setKeepPromotedPrimary(properties.isKeepPromotedPrimary());
        settings.setDataDirectory(properties.getDataDirectory());
        settings.setConfigFile(properties.getConfigFile());
        settings.setScriptPath(properties.getScriptPath());
        settings.setPgCtlCommand(properties.getPgCtlCommand());
        settings.setPsqlCommand(properties.getPsqlCommand());
        settings.setPgRewindCommand(properties.getPgRewindCommand());
        settings.setLocalHost(properties.getLocalHost());
        settings.setLocalPort(properties.getLocalPort());
        settings.setLocalDatabase(properties.getLocalDatabase());
        settings.setPrimarySlotName(properties.getPrimarySlotName());
        settings.setExtraPrimaryConnInfo(properties.getExtraPrimaryConnInfo());
        settings.setStartupWaitSeconds(properties.getStartupWaitSeconds());
        settings.setCommandTimeoutSeconds(properties.getCommandTimeoutSeconds());
        settings.setRemoteExecutionEnabled(properties.isRemoteExecutionEnabled());
        settings.setRemoteExecutorCommand(properties.getRemoteExecutorCommand());
        settings.setRemoteExecutorPassword(properties.getRemoteExecutorPassword());
        settings.setFailbackDataDirectory(properties.getFailbackDataDirectory());
        settings.setFailbackConfigFile(properties.getFailbackConfigFile());
        settings.setFailbackScriptPath(properties.getFailbackScriptPath());
        settings.setFailbackPgCtlCommand(properties.getFailbackPgCtlCommand());
        settings.setFailbackPsqlCommand(properties.getFailbackPsqlCommand());
        settings.setFailbackPgRewindCommand(properties.getFailbackPgRewindCommand());
        settings.setFailbackLocalHost(properties.getFailbackLocalHost());
        settings.setFailbackLocalPort(properties.getFailbackLocalPort());
        settings.setFailbackLocalDatabase(properties.getFailbackLocalDatabase());
        settings.setFailbackPrimarySlotName(properties.getFailbackPrimarySlotName());
        settings.setFailbackExtraPrimaryConnInfo(properties.getFailbackExtraPrimaryConnInfo());
        settings.setFailbackStartupWaitSeconds(properties.getFailbackStartupWaitSeconds());
        settings.setFailbackCommandTimeoutSeconds(properties.getFailbackCommandTimeoutSeconds());
        settings.setFailbackRemoteExecutionEnabled(properties.isFailbackRemoteExecutionEnabled());
        settings.setFailbackRemoteExecutorCommand(properties.getFailbackRemoteExecutorCommand());
        settings.setFailbackRemoteExecutorPassword(properties.getFailbackRemoteExecutorPassword());
        return settings;
    }

    private DataSource createDataSource(SpringDataSourceProperties.NodeProperties node, String defaultPoolName, boolean failFast) {
        boolean slavePool = "dbguardian-slave-pool".equals(defaultPoolName);
        HikariDataSource dataSource = new HikariDataSource();
        dataSource.setJdbcUrl(node.getUrl());
        dataSource.setUsername(node.getUsername());
        dataSource.setPassword(node.getPassword());
        if (node.getDriverClassName() != null && !node.getDriverClassName().trim().isEmpty()) {
            dataSource.setDriverClassName(node.getDriverClassName());
        }
        configureDriverTimeouts(dataSource, node.getUrl());
        dataSource.setMaximumPoolSize(node.getHikari().getMaximumPoolSize());
        dataSource.setMinimumIdle(failFast ? node.getHikari().getMinimumIdle() : 0);
        long configuredTimeout = node.getHikari().getConnectionTimeout();
        if (slavePool && configuredTimeout == 30000L) {
            dataSource.setConnectionTimeout(3000L);
            dataSource.setValidationTimeout(1500L);
        } else {
            dataSource.setConnectionTimeout(configuredTimeout);
        }
        dataSource.setIdleTimeout(node.getHikari().getIdleTimeout());
        dataSource.setMaxLifetime(node.getHikari().getMaxLifetime());
        dataSource.setPoolName(node.getHikari().getPoolName() != null ? node.getHikari().getPoolName() : defaultPoolName);
        dataSource.setConnectionTestQuery("SELECT 1");
        if (!failFast) {
            dataSource.setInitializationFailTimeout(-1L);
        }
        return dataSource;
    }

    private void configureDriverTimeouts(HikariDataSource dataSource, String url) {
        if (url == null) {
            return;
        }
        String lowerUrl = url.toLowerCase();
        if (lowerUrl.startsWith("jdbc:mysql:") || lowerUrl.startsWith("jdbc:mariadb:")) {
            if (!lowerUrl.contains("connecttimeout=")) {
                dataSource.addDataSourceProperty("connectTimeout", "3000");
            }
            if (!lowerUrl.contains("sockettimeout=")) {
                dataSource.addDataSourceProperty("socketTimeout", "10000");
            }
        } else if (lowerUrl.startsWith("jdbc:postgresql:")) {
            if (!lowerUrl.contains("connecttimeout=")) {
                dataSource.addDataSourceProperty("connectTimeout", "3");
            }
            if (!lowerUrl.contains("sockettimeout=")) {
                dataSource.addDataSourceProperty("socketTimeout", "10");
            }
        }
    }
}
