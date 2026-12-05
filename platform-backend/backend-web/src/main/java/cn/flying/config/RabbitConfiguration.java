package cn.flying.config;

import org.springframework.amqp.core.*;
import org.springframework.amqp.support.converter.Jackson2JsonMessageConverter;
import org.springframework.amqp.support.converter.MessageConverter;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * RabbitMQ configuration with configurable Quorum Queues (RabbitMQ 4.x) and dead letter queues.
 */
@Configuration
public class RabbitConfiguration {

    @Value("${record-platform.rabbitmq.quorum-queues.enabled:true}")
    private boolean quorumQueuesEnabled = true;

    /**
     * Configure quorum queue mode for unit tests or programmatic overrides.
     *
     * @param quorumQueuesEnabled whether declared durable queues use {@code x-queue-type=quorum}
     */
    void setQuorumQueuesEnabled(boolean quorumQueuesEnabled) {
        this.quorumQueuesEnabled = quorumQueuesEnabled;
    }

    /**
     * Build a durable queue configured as a RabbitMQ Quorum Queue when enabled.
     *
     * @param name queue name
     * @return preconfigured {@link QueueBuilder}
     */
    private QueueBuilder durableQueue(String name) {
        QueueBuilder builder = QueueBuilder.durable(name);
        return quorumQueuesEnabled ? builder.quorum() : builder;
    }

    // ==================== Mail Queue (existing) ====================
    @Bean("mailQueue")
    public Queue mailQueue() {
        return durableQueue("mail").build();
    }

    // ==================== File Exchange ====================
    @Bean
    public TopicExchange fileExchange() {
        return ExchangeBuilder.topicExchange("file.exchange").durable(true).build();
    }

    // ==================== Dead Letter Exchange ====================
    @Bean
    public DirectExchange fileDlx() {
        return ExchangeBuilder.directExchange("file.dlx").durable(true).build();
    }

    // ==================== File Stored Queue + DLQ ====================
    @Bean
    public Queue fileStoredQueue() {
        return durableQueue("file.stored.queue")
                .withArgument("x-dead-letter-exchange", "file.dlx")
                .withArgument("x-dead-letter-routing-key", "file.stored.dlq")
                .build();
    }

    @Bean
    public Binding fileStoredBinding() {
        return BindingBuilder.bind(fileStoredQueue())
                .to(fileExchange())
                .with("file.stored");
    }

    @Bean
    public Queue fileStoredDlq() {
        return durableQueue("file.stored.dlq").build();
    }

    @Bean
    public Binding fileStoredDlqBinding() {
        return BindingBuilder.bind(fileStoredDlq())
                .to(fileDlx())
                .with("file.stored.dlq");
    }

    // ==================== File Deleted Queue + DLQ ====================
    @Bean
    public Queue fileDeletedQueue() {
        return durableQueue("file.deleted.queue")
                .withArgument("x-dead-letter-exchange", "file.dlx")
                .withArgument("x-dead-letter-routing-key", "file.deleted.dlq")
                .build();
    }

    @Bean
    public Binding fileDeletedBinding() {
        return BindingBuilder.bind(fileDeletedQueue())
                .to(fileExchange())
                .with("file.deleted");
    }

    @Bean
    public Queue fileDeletedDlq() {
        return durableQueue("file.deleted.dlq").build();
    }

    @Bean
    public Binding fileDeletedDlqBinding() {
        return BindingBuilder.bind(fileDeletedDlq())
                .to(fileDlx())
                .with("file.deleted.dlq");
    }

    // ==================== Message Converter ====================
    @Bean
    public MessageConverter jsonMessageConverter() {
        return new Jackson2JsonMessageConverter();
    }
}
