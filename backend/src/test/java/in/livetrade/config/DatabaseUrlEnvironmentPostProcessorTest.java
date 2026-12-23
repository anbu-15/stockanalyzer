package in.livetrade.config;

import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringApplication;
import org.springframework.mock.env.MockEnvironment;

import static org.junit.jupiter.api.Assertions.assertEquals;

class DatabaseUrlEnvironmentPostProcessorTest {

    @Test
    void convertsPostgresUrlToSpringJdbcProperties() {
        MockEnvironment env = new MockEnvironment()
            .withProperty("DATABASE_URL", "postgres://user1:p%40ss@db.example.com:5432/livetrade?sslmode=require");
        new DatabaseUrlEnvironmentPostProcessor().postProcessEnvironment(env, new SpringApplication());

        assertEquals("jdbc:postgresql://db.example.com:5432/livetrade?sslmode=require", env.getProperty("spring.datasource.url"));
        assertEquals("user1", env.getProperty("spring.datasource.username"));
        assertEquals("p@ss", env.getProperty("spring.datasource.password"));
    }
}
