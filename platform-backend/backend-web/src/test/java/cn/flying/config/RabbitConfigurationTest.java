package cn.flying.config;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.core.Binding;
import org.springframework.amqp.core.DirectExchange;
import org.springframework.amqp.core.Queue;
import org.springframework.amqp.core.TopicExchange;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Unit tests for RabbitMQ quorum queue declarations and fallback toggle.
 */
@DisplayName("RabbitConfiguration Tests")
class RabbitConfigurationTest {

    @Test
    @DisplayName("should declare all queues as quorum queues with DLX arguments by default")
    void shouldDeclareQuorumQueuesByDefault() {
        RabbitConfiguration configuration = new RabbitConfiguration();

        Queue mail = configuration.mailQueue();
        Queue fileStored = configuration.fileStoredQueue();
        Queue fileStoredDlq = configuration.fileStoredDlq();
        Queue fileDeleted = configuration.fileDeletedQueue();
        Queue fileDeletedDlq = configuration.fileDeletedDlq();

        for (Queue queue : new Queue[]{mail, fileStored, fileStoredDlq, fileDeleted, fileDeletedDlq}) {
            assertThat(queue.isDurable()).isTrue();
            assertThat(queue.getArguments()).containsEntry("x-queue-type", "quorum");
        }

        assertThat(fileStored.getArguments())
                .containsEntry("x-dead-letter-exchange", "file.dlx")
                .containsEntry("x-dead-letter-routing-key", "file.stored.dlq");
        assertThat(fileDeleted.getArguments())
                .containsEntry("x-dead-letter-exchange", "file.dlx")
                .containsEntry("x-dead-letter-routing-key", "file.deleted.dlq");

        TopicExchange fileExchange = configuration.fileExchange();
        DirectExchange fileDlx = configuration.fileDlx();
        assertThat(fileExchange.getName()).isEqualTo("file.exchange");
        assertThat(fileDlx.getName()).isEqualTo("file.dlx");

        Binding storedBinding = configuration.fileStoredBinding();
        Binding storedDlqBinding = configuration.fileStoredDlqBinding();
        Binding deletedBinding = configuration.fileDeletedBinding();
        Binding deletedDlqBinding = configuration.fileDeletedDlqBinding();
        assertThat(storedBinding.getRoutingKey()).isEqualTo("file.stored");
        assertThat(storedDlqBinding.getRoutingKey()).isEqualTo("file.stored.dlq");
        assertThat(deletedBinding.getRoutingKey()).isEqualTo("file.deleted");
        assertThat(deletedDlqBinding.getRoutingKey()).isEqualTo("file.deleted.dlq");
        assertThat(configuration.jsonMessageConverter()).isNotNull();
    }

    @Test
    @DisplayName("should declare classic durable queues when quorum queues are disabled")
    void shouldAllowRollbackToClassicQueuesWhenDisabled() {
        RabbitConfiguration configuration = new RabbitConfiguration();
        configuration.setQuorumQueuesEnabled(false);

        Queue mail = configuration.mailQueue();
        Queue fileStored = configuration.fileStoredQueue();
        Queue fileStoredDlq = configuration.fileStoredDlq();
        Queue fileDeleted = configuration.fileDeletedQueue();
        Queue fileDeletedDlq = configuration.fileDeletedDlq();

        for (Queue queue : new Queue[]{mail, fileStored, fileStoredDlq, fileDeleted, fileDeletedDlq}) {
            assertThat(queue.isDurable()).isTrue();
            assertThat(queue.getArguments()).doesNotContainKey("x-queue-type");
        }

        assertThat(fileStored.getArguments())
                .containsEntry("x-dead-letter-exchange", "file.dlx")
                .containsEntry("x-dead-letter-routing-key", "file.stored.dlq");
        assertThat(fileDeleted.getArguments())
                .containsEntry("x-dead-letter-exchange", "file.dlx")
                .containsEntry("x-dead-letter-routing-key", "file.deleted.dlq");
    }
}
