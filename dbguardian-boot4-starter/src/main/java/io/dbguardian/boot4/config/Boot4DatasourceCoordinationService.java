package io.dbguardian.boot4.config;

import io.dbguardian.spring.coordination.DatasourceCoordinationService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.RedisTemplate;

/**
 * Spring Boot 4 / Spring Data Redis 4.x 适配版分布式协调服务。
 *
 * <p>dbguardian-spring-support 基于 Spring Data Redis 2.7 编译，
 * {@code RedisTemplate.convertAndSend(String, Object)} 在 2.7 中的返回值为 {@code void}，
 * 而在 Spring Data Redis 3.x/4.x 中返回值为 {@code Long}。
 * 本类在 Boot 4 模块中直接针对 Spring Data Redis 4.x 编译覆写消息广播方法，
 * 避免在 Boot 4 运行期触发 {@link NoSuchMethodError}，同时不改动已有共享模块。</p>
 */
public class Boot4DatasourceCoordinationService extends DatasourceCoordinationService {

    private static final Logger log = LoggerFactory.getLogger(Boot4DatasourceCoordinationService.class);

    private static final String MASTER_STATUS_KEY = "dbguardian:datasource:master:status";
    private static final String STATUS_CHANNEL = "dbguardian:datasource:status:channel";

    private RedisTemplate<String, Object> boot4RedisTemplate;

    @Override
    public void setRedisTemplate(RedisTemplate<String, Object> redisTemplate) {
        this.boot4RedisTemplate = redisTemplate;
        super.setRedisTemplate(redisTemplate);
    }

    @Override
    public void setMasterStatus(String status) {
        if (boot4RedisTemplate == null) {
            return;
        }
        try {
            boot4RedisTemplate.opsForValue().set(MASTER_STATUS_KEY, status);
            log.info("更新主库状态到Redis: {}", status);
            broadcastStatusMessage(status);
        } catch (Exception ex) {
            log.error("设置主库状态失败: {}", ex.getMessage());
        }
    }

    @Override
    public void broadcastFailoverEvent(String oldMasterId, String newMasterId) {
        if (boot4RedisTemplate == null) {
            return;
        }
        try {
            String message = String.format("FAILOVER:%s:%s", oldMasterId, newMasterId);
            boot4RedisTemplate.convertAndSend(STATUS_CHANNEL, message);
        } catch (Exception ex) {
            log.error("广播故障转移事件失败: {}", ex.getMessage());
        }
    }

    @Override
    public void broadcastFailbackCompleted(String primaryId, String replicaId) {
        broadcastStatusMessage("FAILBACK:" + primaryId + ":" + replicaId);
    }

    @Override
    public void broadcastRecoveryStage(String stage, String sourceNodeId, String targetNodeId, String reason) {
        if (boot4RedisTemplate == null) {
            return;
        }
        try {
            String message = String.format(
                    "RECOVERY_STAGE:%s:%s:%s:%s",
                    nullToEmpty(stage),
                    nullToEmpty(sourceNodeId),
                    nullToEmpty(targetNodeId),
                    nullToEmpty(reason)
            );
            boot4RedisTemplate.convertAndSend(STATUS_CHANNEL, message);
        } catch (Exception ex) {
            log.error("广播恢复阶段失败: {}", ex.getMessage());
        }
    }

    @Override
    public void broadcastSlaveStatus(String slaveId, boolean available) {
        if (boot4RedisTemplate == null) {
            return;
        }
        try {
            String message = String.format("SLAVE_STATUS:%s:%s", slaveId, available);
            boot4RedisTemplate.convertAndSend(STATUS_CHANNEL, message);
        } catch (Exception ex) {
            log.error("广播从库状态变更失败: {}", ex.getMessage());
        }
    }

    private void broadcastStatusMessage(String status) {
        if (boot4RedisTemplate == null) {
            return;
        }
        try {
            boot4RedisTemplate.convertAndSend(STATUS_CHANNEL, status);
            log.info("广播状态变更: {}", status);
        } catch (Exception ex) {
            log.error("广播状态变更失败: {}", ex.getMessage());
        }
    }

    private String nullToEmpty(String value) {
        return value == null ? "" : value;
    }
}
