package plumb.testsupport;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.PartitionInfo;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.testcontainers.kafka.KafkaContainer;

/**
 * One single-broker Kafka container (KRaft) per test JVM, as in {@code compose.yaml}, with automatic
 * topic creation off: the outbox relay creates its topics.
 *
 * <p>In a Spring test that runs the outbox relay:
 *
 * <pre>{@code
 * @DynamicPropertySource
 * static void kafka(DynamicPropertyRegistry registry) {
 *     PlumbKafka.registerProperties(registry);
 * }
 * }</pre>
 *
 * <p>The container starts the first time this class is used and is shared by every test class in
 * the JVM; Testcontainers removes it when the JVM exits. Tests share its topics, so each reads only
 * the keys it wrote.
 */
public final class PlumbKafka {

    /** Keep in step with the image in {@code compose.yaml}. */
    public static final String IMAGE = "apache/kafka:4.4.0";

    private static final KafkaContainer CONTAINER = start();

    private PlumbKafka() {}

    private static KafkaContainer start() {
        KafkaContainer container =
                new KafkaContainer(IMAGE).withEnv("KAFKA_AUTO_CREATE_TOPICS_ENABLE", "false");
        container.start();
        return container;
    }

    /** The shared container's bootstrap servers. */
    public static String bootstrapServers() {
        return CONTAINER.getBootstrapServers();
    }

    /** Points the outbox relay at the container. */
    public static void registerProperties(DynamicPropertyRegistry registry) {
        registry.add("plumb.outbox.relay.bootstrap-servers", PlumbKafka::bootstrapServers);
    }

    /**
     * Every record in the topic now, each partition's in offset order. A key's records are all in
     * one partition, so filtering this list by key gives that key's records in the order they were
     * sent.
     */
    public static List<ConsumerRecord<String, String>> records(String topic) {
        return records(bootstrapServers(), topic);
    }

    /** As {@link #records(String)}, from another Kafka: one a test runs on its own. */
    public static List<ConsumerRecord<String, String>> records(String bootstrapServers, String topic) {
        Properties config = new Properties();
        config.putAll(
                Map.of(
                        ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrapServers,
                        ConsumerConfig.GROUP_ID_CONFIG, "test-" + UUID.randomUUID(),
                        ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, "false"));
        try (KafkaConsumer<String, String> consumer =
                new KafkaConsumer<>(config, new StringDeserializer(), new StringDeserializer())) {
            List<TopicPartition> partitions = new ArrayList<>();
            for (PartitionInfo partition : consumer.partitionsFor(topic, Duration.ofSeconds(10))) {
                partitions.add(new TopicPartition(topic, partition.partition()));
            }
            List<ConsumerRecord<String, String>> records = new ArrayList<>();
            for (TopicPartition partition : partitions) {
                consumer.assign(List.of(partition));
                consumer.seekToBeginning(List.of(partition));
                long end = consumer.endOffsets(List.of(partition)).get(partition);
                long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
                while (consumer.position(partition) < end) {
                    if (System.nanoTime() > deadline) {
                        throw new IllegalStateException("Timed out reading " + partition);
                    }
                    consumer.poll(Duration.ofMillis(200)).records(partition).forEach(records::add);
                }
            }
            return records;
        }
    }
}
