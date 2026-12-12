package com.payforge.outbox;

import org.apache.kafka.clients.admin.NewTopic;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.config.TopicBuilder;

/** Declares the topic; Spring's KafkaAdmin creates it at startup if it does not exist. */
@Configuration
@ConditionalOnProperty(name = "payforge.outbox.transport", havingValue = "kafka", matchIfMissing = true)
class KafkaTopics {

	// 3 partitions: events of different payments can be consumed in parallel, while all events
	// of ONE payment (same key) go to the same partition and stay in order.
	@Bean
	NewTopic paymentEventsTopic(OutboxProperties properties) {
		return TopicBuilder.name(properties.topic()).partitions(3).replicas(1).build();
	}

}
