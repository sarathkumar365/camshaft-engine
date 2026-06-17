package dev.sarathkumarks.camshaft.config;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Configuration;

@Configuration
@EnableConfigurationProperties(WorkflowStepHttpProperties.class)
public class WorkflowStepHttpConfig {
}

