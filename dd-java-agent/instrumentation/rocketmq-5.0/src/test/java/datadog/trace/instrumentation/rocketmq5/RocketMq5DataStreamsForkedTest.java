package datadog.trace.instrumentation.rocketmq5;

import static datadog.trace.api.config.GeneralConfig.DATA_STREAMS_ENABLED;
import static datadog.trace.api.datastreams.PathwayContext.PROPAGATION_KEY_BASE64;
import static datadog.trace.bootstrap.instrumentation.api.AgentPropagation.extractContextAndGetSpanContext;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.activateSpan;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.startSpan;
import static datadog.trace.instrumentation.rocketmq5.MessageViewGetter.GetterView;
import static java.util.Collections.emptyMap;
import static java.util.Collections.singleton;
import static java.util.Collections.singletonList;
import static java.util.concurrent.Executors.newFixedThreadPool;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.apache.rocketmq.client.apis.consumer.ConsumeResult.SUCCESS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import apache.rocketmq.v2.Code;
import apache.rocketmq.v2.MessageQueue;
import apache.rocketmq.v2.ReceiveMessageRequest;
import apache.rocketmq.v2.Resource;
import apache.rocketmq.v2.Status;
import datadog.context.ContextScope;
import datadog.metrics.api.Histograms;
import datadog.metrics.impl.DDSketchHistograms;
import datadog.trace.agent.test.AbstractInstrumentationTest;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.core.datastreams.StatsGroup;
import datadog.trace.test.junit.utils.config.WithConfig;
import datadog.trace.test.util.PollingConditions;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.stream.Stream;
import org.apache.rocketmq.client.apis.ClientConfiguration;
import org.apache.rocketmq.client.apis.consumer.MessageListener;
import org.apache.rocketmq.client.apis.message.Message;
import org.apache.rocketmq.client.java.impl.consumer.ReceiveMessageResult;
import org.apache.rocketmq.client.java.impl.producer.ProducerSettings;
import org.apache.rocketmq.client.java.message.MessageBuilderImpl;
import org.apache.rocketmq.client.java.message.MessageViewImpl;
import org.apache.rocketmq.client.java.message.PublishingMessageImpl;
import org.apache.rocketmq.client.java.route.Endpoints;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

@WithConfig(key = DATA_STREAMS_ENABLED, value = "true")
class RocketMq5DataStreamsForkedTest extends AbstractInstrumentationTest {
  private static final String ENDPOINT = "127.0.0.1:8081";
  private static final double DDSKETCH_RELATIVE_ERROR = 0.01;
  private static final int TIMEOUT_SECONDS = 5;

  @BeforeAll
  static void useDDSketch() {
    Histograms.register(DDSketchHistograms.FACTORY);
  }

  @Test
  void concurrentPublishesEncodeTheirOwnTopicUnderOneParent() throws Exception {
    AgentSpan parent = startSpan("test", "parent");
    ExecutorService pool = newFixedThreadPool(2);
    CyclicBarrier ready = new CyclicBarrier(2);
    class Publisher {
      long publish(String topic) throws Exception {
        try (ContextScope ignored = activateSpan(parent)) {
          Message message = new MessageBuilderImpl().setTopic(topic).setBody(new byte[8]).build();
          ProducerSettings settings =
              new ProducerSettings(
                  "producer",
                  new Endpoints(ENDPOINT),
                  null,
                  Duration.ofSeconds(1),
                  singleton(topic));
          ready.await(TIMEOUT_SECONDS, SECONDS);
          PublishingMessageImpl publishing = new PublishingMessageImpl(message, settings, false);
          MessageViewImpl view = MessageViewImpl.fromProtobuf(publishing.toProtobuf());
          return extractContextAndGetSpanContext(view, GetterView).getPathwayContext().getHash();
        }
      }
    }
    Publisher publisher = new Publisher();
    try {
      Future<Long> first = pool.submit(() -> publisher.publish("orders"));
      Future<Long> second = pool.submit(() -> publisher.publish("payments"));
      long orders = first.get(TIMEOUT_SECONDS, SECONDS);
      long payments = second.get(TIMEOUT_SECONDS, SECONDS);
      assertNotEquals(orders, payments);
      new PollingConditions(TIMEOUT_SECONDS)
          .eventually(() -> {
            assertEquals(orders, groups("orders", "out").findFirst().get().getHash());
            assertEquals(payments, groups("payments", "out").findFirst().get().getHash());
          });
    } finally {
      pool.shutdownNow();
      parent.finish();
    }
  }

  @Test
  void transactionReusesCheckpointOnlyWithinOneSend() throws Exception {
    String topic = "transactions";
    ProducerSettings settings =
        new ProducerSettings(
            "producer", new Endpoints(ENDPOINT), null, Duration.ofSeconds(1), singleton(topic));
    Message original = new MessageBuilderImpl().setTopic(topic).setBody(new byte[8]).build();
    for (int i = 0; i < 2; i++) {
      PublishingMessageImpl recorded = new PublishingMessageImpl(original, settings, true);
      PublishingMessageImpl publishing = new PublishingMessageImpl(recorded, settings, true);
      String encoded = recorded.toProtobuf().getUserPropertiesMap().get(PROPAGATION_KEY_BASE64);
      assertNotNull(encoded);
      assertEquals(
          encoded, publishing.toProtobuf().getUserPropertiesMap().get(PROPAGATION_KEY_BASE64));
      assertEquals(
          encoded, publishing.toProtobuf().getUserPropertiesMap().get(PROPAGATION_KEY_BASE64));
    }
    assertFalse(original.getProperties().containsKey(PROPAGATION_KEY_BASE64));
    new PollingConditions(TIMEOUT_SECONDS)
        .eventually(() ->
            assertEquals(
                2, groups(topic, "out").mapToDouble(g -> g.getEdgeLatency().getCount()).sum()));
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void checkpointAtPublishAndDelivery(boolean simple) throws Exception {
    int size = 256;
    String topic = simple ? "simple" : "push";
    Message message =
        new MessageBuilderImpl()
            .setTopic(topic)
            .setBody(new byte[size])
            .addProperty("application", "value")
            .build();
    assertFalse(message.getProperties().containsKey(PROPAGATION_KEY_BASE64));
    Endpoints endpoints = new Endpoints(ENDPOINT);
    ProducerSettings settings =
        new ProducerSettings("producer", endpoints, null, Duration.ofSeconds(1), singleton(topic));
    PublishingMessageImpl publishing = new PublishingMessageImpl(message, settings, false);
    apache.rocketmq.v2.Message wire = publishing.toProtobuf();
    String encoded = wire.getUserPropertiesMap().get(PROPAGATION_KEY_BASE64);
    assertNotNull(encoded);
    assertEquals(
        encoded, publishing.toProtobuf().getUserPropertiesMap().get(PROPAGATION_KEY_BASE64));
    assertEquals("value", wire.getUserPropertiesMap().get("application"));
    assertFalse(message.getProperties().containsKey(PROPAGATION_KEY_BASE64));

    MessageViewImpl view = MessageViewImpl.fromProtobuf(wire);
    ReceiveMessageRequest request =
        ReceiveMessageRequest.newBuilder()
            // A distinct group makes an accidental checkpoint at push prefetch observable.
            .setGroup(Resource.newBuilder().setName(simple ? "stock" : "prefetch"))
            .setMessageQueue(MessageQueue.newBuilder().setTopic(wire.getTopic()))
            .build();
    ReceiveMessageResult result =
        new ReceiveMessageResult(
            endpoints,
            "request",
            Status.newBuilder().setCode(Code.OK).build(),
            singletonList(view));
    new ReceiveSpanFinishingCallback(request, Timer.start(), simple).onSuccess(result);
    if (!simple) {
      assertEquals(SUCCESS, pushListener().consume(view));
    }

    new PollingConditions(TIMEOUT_SECONDS)
        .eventually(() -> {
          assertEquals(
              1, groups(topic, "out").mapToDouble(g -> g.getEdgeLatency().getCount()).sum());
          assertEquals(
              1, groups(topic, "in").mapToDouble(g -> g.getEdgeLatency().getCount()).sum());
          StatsGroup sent = groups(topic, "out").findFirst().get();
          StatsGroup received = groups(topic, "in").findFirst().get();
          assertNotEquals(0, sent.getHash());
          assertEquals(sent.getHash(), received.getParentHash());
          assertEquals("group:stock", received.getTags().getGroup());
          assertTrue(received.getEdgeLatency().getMinValue() >= 0);
          assertEquals(size, sent.getPayloadSize().getMinValue(), size * DDSKETCH_RELATIVE_ERROR);
          assertEquals(
              size, received.getPayloadSize().getMinValue(), size * DDSKETCH_RELATIVE_ERROR);
        });
  }

  /** Exercise the instrumented SDK constructor without starting a network client. */
  private static MessageListener pushListener() throws Exception {
    Class<?> type = Class.forName("org.apache.rocketmq.client.java.impl.consumer.PushConsumerImpl");
    Constructor<?> constructor =
        type.getDeclaredConstructor(
            ClientConfiguration.class,
            String.class,
            Map.class,
            MessageListener.class,
            int.class,
            int.class,
            int.class);
    constructor.setAccessible(true);
    ClientConfiguration config = ClientConfiguration.newBuilder().setEndpoints(ENDPOINT).build();
    MessageListener listener = m -> SUCCESS;
    Object consumer = constructor.newInstance(config, "stock", emptyMap(), listener, 16, 1024, 1);
    Field field = type.getDeclaredField("messageListener");
    field.setAccessible(true);
    return (MessageListener) field.get(consumer);
  }

  private static Stream<StatsGroup> groups(String topic, String direction) {
    return dsmWriter.getGroups().stream()
        .filter(g ->
            g.getTags()
                .hasAllTags(
                    new String[] {"type:rocketmq", "topic:" + topic, "direction:" + direction}));
  }
}
