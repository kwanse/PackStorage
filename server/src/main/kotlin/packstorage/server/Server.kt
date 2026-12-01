package packstorage.server

import java.nio.file.Path
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.autoconfigure.SpringBootApplication
import org.springframework.boot.runApplication
import org.springframework.context.annotation.Bean
import packstorage.BlockStore

@SpringBootApplication(proxyBeanMethods = false)
class Server {
    @Bean(destroyMethod = "close")
    fun blockStore(@Value("\${packstorage.directory:./blocks}") directory: String) =
        BlockStore(Path.of(directory))
}

fun main(args: Array<String>) {
    runApplication<Server>(*args)
}
