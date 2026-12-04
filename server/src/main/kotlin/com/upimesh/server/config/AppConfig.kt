package com.upimesh.server.config

import com.upimesh.server.core.AccountService
import com.upimesh.server.core.DemoSeeder
import com.upimesh.server.core.EventBus
import com.upimesh.server.core.IngestService
import com.upimesh.server.core.LedgerStore
import com.upimesh.server.core.MeshSimulator
import com.upimesh.server.core.ServerConfig
import com.upimesh.server.core.ServerKeyring
import com.upimesh.server.store.JdbcLedgerStore
import org.slf4j.LoggerFactory
import org.springframework.boot.ApplicationRunner
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.transaction.support.TransactionTemplate
import org.springframework.web.servlet.config.annotation.CorsRegistry
import org.springframework.web.servlet.config.annotation.ViewControllerRegistry
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer
import java.nio.file.Path

/** Everything under "upi:" in application.yml. Spring fills these in through the setters. */
@ConfigurationProperties(prefix = "upi")
class UpiProperties {
    var keysFile: String = "data/server-keys.properties"
    var corsOrigins: List<String> = listOf("http://localhost:5173", "http://localhost:3000", "http://127.0.0.1:5173")
    var simulatorEnabled: Boolean = true
    var seedDemoData: Boolean = true
    var allowOpeningBalance: Boolean = true
    var maxWalletPaise: Long = 200_000
    var certificateValidityHours: Long = 168
    var maxPacketAgeHours: Long = 168
    var bridgeUploadsPerMinute: Int = 240
}

@Configuration
class AppConfig(private val props: UpiProperties) : WebMvcConfigurer {

    private val log = LoggerFactory.getLogger(AppConfig::class.java)

    @Bean
    fun serverConfig() = ServerConfig(
        maxWalletPaise = props.maxWalletPaise,
        certificateValidityMillis = props.certificateValidityHours * 3_600_000,
        allowOpeningBalance = props.allowOpeningBalance,
        maxPacketAgeMillis = props.maxPacketAgeHours * 3_600_000,
        bridgeUploadsPerMinute = props.bridgeUploadsPerMinute,
    )

    @Bean
    fun serverKeyring(): ServerKeyring {
        val ring = ServerKeyring.loadOrCreate(Path.of(props.keysFile))
        log.info("Server keys loaded from {} (key id {})", Path.of(props.keysFile).toAbsolutePath(), ring.keyId)
        return ring
    }

    @Bean
    fun eventBus() = EventBus()

    @Bean
    fun ledgerStore(jdbc: JdbcClient, tx: TransactionTemplate): LedgerStore = JdbcLedgerStore(jdbc, tx)

    @Bean
    fun accountService(store: LedgerStore, keys: ServerKeyring, events: EventBus, config: ServerConfig) =
        AccountService(store, keys, events, config)

    @Bean
    fun ingestService(store: LedgerStore, keys: ServerKeyring, events: EventBus, config: ServerConfig) =
        IngestService(store, keys, events, config)

    @Bean(destroyMethod = "close")
    fun meshSimulator(accounts: AccountService, ingest: IngestService, events: EventBus) =
        MeshSimulator(accounts, ingest, events)

    /** Fills an empty database with the demo people and phones (PIN 1234 for everyone). */
    @Bean
    fun demoSeeder(store: LedgerStore, accounts: AccountService, sim: MeshSimulator) = ApplicationRunner {
        if (props.simulatorEnabled && props.seedDemoData && store.listUsers().isEmpty()) {
            DemoSeeder.seed(accounts, sim)
            log.info("Demo data seeded: alice, bob, carol, dave, eve, frank @demo (PIN {}), 6 simulated phones", DemoSeeder.PIN)
        }
    }

    override fun addCorsMappings(registry: CorsRegistry) {
        registry.addMapping("/api/**")
            .allowedOrigins(*props.corsOrigins.toTypedArray())
            .allowedMethods("GET", "POST", "PATCH", "PUT", "DELETE", "OPTIONS")
            .allowedHeaders("*")
            .exposedHeaders("Location")
    }

    override fun addViewControllers(registry: ViewControllerRegistry) {
        registry.addRedirectViewController("/", "/dev/")
        registry.addViewController("/dev/").setViewName("forward:/dev/index.html")
    }
}
