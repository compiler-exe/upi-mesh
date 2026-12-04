package com.upimesh.server

import org.springframework.boot.autoconfigure.SpringBootApplication
import org.springframework.boot.context.properties.ConfigurationPropertiesScan
import org.springframework.boot.runApplication
import org.springframework.scheduling.annotation.EnableScheduling

/**
 * Run:  ./gradlew :server:bootRun          (Windows: gradlew.bat :server:bootRun)
 * Then: http://localhost:8080/dev/         bare test console
 *       http://localhost:8080/swagger-ui   every endpoint, with "Try it out"
 */
@SpringBootApplication
@ConfigurationPropertiesScan
@EnableScheduling
class UpiMeshApplication

fun main(args: Array<String>) {
    runApplication<UpiMeshApplication>(*args)
}
