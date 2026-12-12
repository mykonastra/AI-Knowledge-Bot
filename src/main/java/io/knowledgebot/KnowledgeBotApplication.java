package io.knowledgebot;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.security.autoconfigure.UserDetailsServiceAutoConfiguration;

@SpringBootApplication(exclude = UserDetailsServiceAutoConfiguration.class)
@EnableConfigurationProperties(KnowledgeSettings.class)
public class KnowledgeBotApplication {
    public static void main(String[] args) {
        SpringApplication.run(KnowledgeBotApplication.class, args);
    }
}
