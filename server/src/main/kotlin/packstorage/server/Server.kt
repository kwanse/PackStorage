package packstorage.server

import java.net.InetAddress
import java.nio.file.Path
import java.time.Clock
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.autoconfigure.SpringBootApplication
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.boot.runApplication
import org.springframework.boot.web.server.AbstractConfigurableWebServerFactory
import org.springframework.boot.web.server.Ssl
import org.springframework.boot.web.server.WebServerFactoryCustomizer
import org.springframework.context.annotation.Bean
import packstorage.BlockStore
import packstorage.SealedReadMode

@SpringBootApplication(proxyBeanMethods = false)
@EnableConfigurationProperties(RingProperties::class)
class Server {
    @Bean
    fun restrictPlainHttpToLoopback() = WebServerFactoryCustomizer<AbstractConfigurableWebServerFactory> { factory ->
        if (!Ssl.isEnabled(factory.ssl)) {
            val address = factory.address ?: InetAddress.getLoopbackAddress()
            require(address.isLoopbackAddress) {
                "Configure server.ssl to accept connections on a non-loopback address"
            }
            factory.address = address
        }
    }

    @Bean(destroyMethod = "close")
    fun blockStore(
        @Value("\${packstorage.directory:./blocks}") directory: String,
        @Value("\${packstorage.sealed-reads:POSITIONAL}") mode: SealedReadMode,
        rings: RingProperties,
    ) = BlockStore(Path.of(directory), mode, Clock.systemUTC(), rings.policy())
}

fun main(args: Array<String>) {
    runApplication<Server>(*args)
}
