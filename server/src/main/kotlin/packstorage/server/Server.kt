package packstorage.server

import java.nio.file.Path
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.autoconfigure.SpringBootApplication
import org.springframework.boot.runApplication
import org.springframework.context.annotation.Bean
import packstorage.BlockStore
import packstorage.SealedReadMode

@SpringBootApplication(proxyBeanMethods = false)
class Server {
    @Bean(destroyMethod = "close")
    fun blockStore(
        @Value("\${packstorage.directory:./blocks}") directory: String,
        @Value("\${packstorage.sealed-reads:POSITIONAL}") mode: SealedReadMode,
    ) = BlockStore(Path.of(directory), mode)
}

fun main(args: Array<String>) {
    runApplication<Server>(*args)
}
