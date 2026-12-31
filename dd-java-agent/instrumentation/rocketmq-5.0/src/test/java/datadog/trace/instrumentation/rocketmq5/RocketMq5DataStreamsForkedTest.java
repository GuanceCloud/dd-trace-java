package datadog.trace.instrumentation.rocketmq5;

import static datadog.trace.api.config.GeneralConfig.DATA_STREAMS_ENABLED;
import static datadog.trace.api.config.TracerConfig.TRACE_PROPAGATION_BEHAVIOR_EXTRACT;
import static datadog.trace.api.datastreams.PathwayContext.PROPAGATION_KEY_BASE64;
import static datadog.trace.bootstrap.instrumentation.api.AgentPropagation.extractContextAndGetSpanContext;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.activateSpan;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.startSpan;
import static datadog.trace.instrumentation.rocketmq5.MessageViewGetter.GetterView;
import static java.util.Arrays.asList;
import static java.util.Collections.emptyMap;
import static java.util.Collections.singleton;
import static java.util.concurrent.Executors.newFixedThreadPool;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.apache.rocketmq.client.apis.consumer.ConsumeResult.SUCCESS;
import static org.apache.rocketmq.shaded.com.google.common.util.concurrent.Futures.immediateFuture;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import apache.rocketmq.v2.Code;
import apache.rocketmq.v2.MessageQueue;
import apache.rocketmq.v2.ReceiveMessageRequest;
import apache.rocketmq.v2.ReceiveMessageResponse;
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
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.stream.Stream;
import org.apache.rocketmq.client.apis.ClientConfiguration;
import org.apache.rocketmq.client.apis.consumer.MessageListener;
import org.apache.rocketmq.client.apis.message.Message;
import org.apache.rocketmq.client.java.impl.ClientImpl;
import org.apache.rocketmq.client.java.impl.ClientManager;
import org.apache.rocketmq.client.java.impl.consumer.ReceiveMessageResult;
import org.apache.rocketmq.client.java.impl.producer.ProducerSettings;
import org.apache.rocketmq.client.java.message.MessageBuilderImpl;
import org.apache.rocketmq.client.java.message.MessageViewImpl;
import org.apache.rocketmq.client.java.message.PublishingMessageImpl;
import org.apache.rocketmq.client.java.route.Broker;
import org.apache.rocketmq.client.java.route.Endpoints;
import org.apache.rocketmq.client.java.route.MessageQueueImpl;
import org.apache.rocketmq.client.java.rpc.Context;
import org.apache.rocketmq.client.java.rpc.RpcInvocation;
import org.apache.rocketmq.shaded.com.google.common.util.concurrent.ListenableFuture;
import org.apache.rocketmq.shaded.io.grpc.Metadata;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.objenesis.ObjenesisStd;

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

  @ParameterizedTest
  @CsvSource({"127, false, true", "128, false, false", "128, true, true"})
  void proxyCountsFinalProperties(int count, boolean forwarded, boolean fits) throws Exception {
    Map<String, String> properties = new HashMap<>();
    properties.put("traceparent", "existing");
    if (forwarded) {
      properties.put("DD-Pathway-Ctx-Base64", "old");
    }
    while (properties.size() < count) {
      properties.put("key" + properties.size(), "value");
    }
    checkProxyBudget("count-" + count + "-" + forwarded, properties, fits);
  }

  @ParameterizedTest
  @ValueSource(ints = {-1, 0, 1})
  void proxyCountsUtf8TagAndEveryKey(int excess) throws Exception {
    // An eight-byte hash and two six-byte millisecond timestamps encode to 28 ASCII bytes.
    int header = PROPAGATION_KEY_BASE64.length() + 28;
    int system = "标签first🌐".getBytes(StandardCharsets.UTF_8).length;
    int padding = 16384 + excess - header - system - "x界".getBytes(StandardCharsets.UTF_8).length;
    Map<String, String> properties = new HashMap<>();
    properties.put("x", "界" + new String(new char[padding]).replace('\0', 'a'));
    properties.put("DD-Pathway-Ctx-Base64", "old");
    checkProxyBudget("bytes-" + (16384 + excess), properties, excess <= 0);
  }

  private static void checkProxyBudget(String topic, Map<String, String> properties, boolean fits)
      throws Exception {
    Message original = mock(Message.class);
    when(original.getTopic()).thenReturn(topic);
    when(original.getBody()).thenAnswer(invocation -> ByteBuffer.wrap(new byte[] {42}));
    when(original.getProperties()).thenReturn(properties);
    when(original.getTag()).thenReturn(Optional.of("标签"));
    when(original.getKeys()).thenReturn(asList("first", "🌐"));
    ProducerSettings settings =
        new ProducerSettings(
            "producer", new Endpoints(ENDPOINT), null, Duration.ofSeconds(1), singleton(topic));
    Map<String, String> expected = new HashMap<>(properties);
    AgentSpan parent = startSpan("test", "parent");
    try (ContextScope ignored = activateSpan(parent)) {
      PublishingMessageImpl recorded = new PublishingMessageImpl(original, settings, true);
      PublishingMessageImpl publishing = new PublishingMessageImpl(recorded, settings, true);
      apache.rocketmq.v2.Message wire = publishing.toProtobuf();
      if (fits) {
        String encoded = wire.getUserPropertiesMap().get(PROPAGATION_KEY_BASE64);
        assertNotNull(encoded);
        expected.remove("DD-Pathway-Ctx-Base64");
        expected.put(PROPAGATION_KEY_BASE64, encoded);
      } else {
        assertFalse(parent.spanContext().getPathwayContext().isStarted());
      }
      assertEquals(expected, wire.getUserPropertiesMap());
      assertEquals(expected, publishing.toProtobuf().getUserPropertiesMap());
      assertEquals(expected, recorded.toProtobuf().getUserPropertiesMap());
      assertEquals(42, wire.getBody().byteAt(0));
    } finally {
      parent.finish();
    }
    // Wait for the inbox to process a later checkpoint before checking for unwanted points.
    String marker = topic + "-barrier";
    Message barrier = new MessageBuilderImpl().setTopic(marker).setBody(new byte[1]).build();
    new PublishingMessageImpl(barrier, settings, false).toProtobuf();
    new PollingConditions(TIMEOUT_SECONDS)
        .eventually(() -> assertTrue(groups(marker, "out").findAny().isPresent()));
    assertEquals(
        fits ? 1 : 0, groups(topic, "out").mapToDouble(g -> g.getEdgeLatency().getCount()).sum());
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

  @Test
  @WithConfig(key = TRACE_PROPAGATION_BEHAVIOR_EXTRACT, value = "restart")
  void restartedTracePreservesSimpleConsumerPathway() throws Exception {
    checkDelivery(true, "restart");
  }

  @Test
  @WithConfig(key = TRACE_PROPAGATION_BEHAVIOR_EXTRACT, value = "ignore")
  void ignoredTracePreservesPushConsumerPathway() throws Exception {
    checkDelivery(false, "ignore");
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void checkpointAtPublishAndDelivery(boolean simple) throws Exception {
    checkDelivery(simple, simple ? "simple" : "push");
  }

  private static void checkDelivery(boolean simple, String topic) throws Exception {
    int size = 256;
    Message message =
        new MessageBuilderImpl()
            .setTopic(topic)
            .setBody(new byte[size])
            .addProperty("application", "库存🌐")
            .addProperty("DD-Pathway-Ctx-Base64", "previous")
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
    assertEquals("库存🌐", wire.getUserPropertiesMap().get("application"));
    long expected =
        size
            + wire.getUserPropertiesMap().entrySet().stream()
                .mapToLong(e -> (e.getKey() + e.getValue()).getBytes(StandardCharsets.UTF_8).length)
                .sum();
    assertFalse(wire.getUserPropertiesMap().containsKey("DD-Pathway-Ctx-Base64"));
    assertEquals("previous", message.getProperties().get("DD-Pathway-Ctx-Base64"));
    assertFalse(message.getProperties().containsKey(PROPAGATION_KEY_BASE64));

    ReceiveMessageRequest request =
        ReceiveMessageRequest.newBuilder()
            // A distinct group makes an accidental checkpoint at push prefetch observable.
            .setGroup(Resource.newBuilder().setName(simple ? "stock" : "prefetch"))
            .setMessageQueue(MessageQueue.newBuilder().setTopic(wire.getTopic()))
            .build();
    MessageViewImpl view = receive(simple, request, wire, endpoints);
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
          assertEquals(
              expected, sent.getPayloadSize().getMinValue(), expected * DDSKETCH_RELATIVE_ERROR);
          assertEquals(
              expected,
              received.getPayloadSize().getMinValue(),
              expected * DDSKETCH_RELATIVE_ERROR);
        });
  }

  /** Execute the real receive method and response conversion, replacing only the RPC transport. */
  private static MessageViewImpl receive(
      boolean simple,
      ReceiveMessageRequest request,
      apache.rocketmq.v2.Message wire,
      Endpoints endpoints)
      throws Exception {
    Class<?> type =
        Class.forName(
            "org.apache.rocketmq.client.java.impl.consumer."
                + (simple ? "SimpleConsumerImpl" : "PushConsumerImpl"));
    Object consumer = new ObjenesisStd().newInstance(type);
    ClientManager transport = mock(ClientManager.class);
    when(transport.receiveMessage(any(), any(), any(), any()))
        .thenReturn(
            immediateFuture(
                new RpcInvocation<>(
                    asList(
                            ReceiveMessageResponse.newBuilder().setMessage(wire).build(),
                            ReceiveMessageResponse.newBuilder()
                                .setStatus(Status.newBuilder().setCode(Code.OK))
                                .build())
                        .iterator(),
                    new Context(endpoints, new Metadata()))));
    setClientField(consumer, "clientManager", transport);
    setClientField(consumer, "clientId", "test");
    setClientField(
        consumer,
        "clientConfiguration",
        ClientConfiguration.newBuilder().setEndpoints(ENDPOINT).build());
    MessageQueueImpl queue = mock(MessageQueueImpl.class);
    Broker broker = mock(Broker.class);
    when(queue.getBroker()).thenReturn(broker);
    when(broker.getEndpoints()).thenReturn(endpoints);
    Method receive =
        type.getSuperclass()
            .getDeclaredMethod(
                "receiveMessage",
                ReceiveMessageRequest.class,
                MessageQueueImpl.class,
                Duration.class);
    receive.setAccessible(true);
    ListenableFuture<?> future =
        (ListenableFuture<?>) receive.invoke(consumer, request, queue, Duration.ofSeconds(1));
    return ((ReceiveMessageResult) future.get(TIMEOUT_SECONDS, SECONDS))
        .getMessageViewImpls()
        .get(0);
  }

  private static void setClientField(Object consumer, String name, Object value) throws Exception {
    Field field = ClientImpl.class.getDeclaredField(name);
    field.setAccessible(true);
    field.set(consumer, value);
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
