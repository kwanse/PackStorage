package packstorage.server

import java.time.Duration
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.context.annotation.Configuration
import org.springframework.scheduling.annotation.EnableScheduling
import org.springframework.scheduling.annotation.Scheduled
import packstorage.BlockStore

@Configuration(proxyBeanMethods = false)
@EnableScheduling
@ConditionalOnProperty("packstorage.retention.max-age")
class Retention(
    private val store: BlockStore,
    @Value("\${packstorage.retention.max-age}") private val maxAge: Duration,
    @Value("\${packstorage.retention.interval:PT1H}") interval: Duration,
) {
    init {
        require(maxAge >= Duration.ofMillis(1)) { "Retention age must be at least one millisecond" }
        require(interval >= Duration.ofMillis(1)) { "Retention sweep interval must be at least one millisecond" }
    }

    @Scheduled(fixedDelayString = "\${packstorage.retention.interval:PT1H}")
    fun expire() {
        store.expireOlderThan(maxAge)
    }
}
