package com.mt.wms.agent;

import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;

@Configuration
@org.springframework.context.annotation.Profile("!panel | joint")
@EnableScheduling
class AgentConfiguration {}
