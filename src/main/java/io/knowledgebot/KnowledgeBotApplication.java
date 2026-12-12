package io.knowledgebot;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.autoconfigure.security.servlet.UserDetailsServiceAutoConfiguration;
import org.springframework.boot.context.properties.EnableConfigurationProperties;

@SpringBootApplication(exclude = UserDetailsServiceAutoConfiguration.class)
@EnableConfigurationProperties(KnowledgeSettings.class)
public class KnowledgeBotApplication {
    public static void main(String[] args) {
        SpringApplication.run(KnowledgeBotApplication.class, args);
    }
}
