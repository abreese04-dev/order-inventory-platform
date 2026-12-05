package dev.orderplatform.support;

import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.kafka.KafkaContainer;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

/**
 * Real infrastructure for integration tests, same images as docker-compose.yml. Containers are Spring beans, so they
 * live as long as the (cached) application context and are shared by every test class using the same context.
 *
 * <p>Each container is its own nested configuration so a failure-mode test can import only some of them (e.g. leave
 * Kafka or Redis out and point the app at an unreachable address instead).
 */
@TestConfiguration(proxyBeanMethods = false)
@Import({TestcontainersConfiguration.Postgres.class, TestcontainersConfiguration.Redis.class,
        TestcontainersConfiguration.Kafka.class})
public class TestcontainersConfiguration {

    @TestConfiguration(proxyBeanMethods = false)
    public static class Postgres {

        @Bean
        @ServiceConnection
        PostgreSQLContainer postgres() {
            return new PostgreSQLContainer(DockerImageName.parse("postgres:17-alpine"));
        }
    }

    @TestConfiguration(proxyBeanMethods = false)
    public static class Redis {

        @Bean
        @ServiceConnection(name = "redis")
        GenericContainer<?> redis() {
            return new GenericContainer<>(DockerImageName.parse("redis:7-alpine")).withExposedPorts(6379);
        }
    }

    @TestConfiguration(proxyBeanMethods = false)
    public static class Kafka {

        @Bean
        @ServiceConnection
        KafkaContainer kafka() {
            return new KafkaContainer(DockerImageName.parse("apache/kafka:4.2.2"));
        }
    }
}
