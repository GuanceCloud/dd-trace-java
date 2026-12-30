package datadog.trace.instrumentation.pulsar;

import static datadog.trace.api.DDTags.ANALYTICS_SAMPLE_RATE;
import static datadog.trace.api.config.GeneralConfig.DATA_STREAMS_ENABLED;
import static datadog.trace.api.config.TracerConfig.TRACE_PROPAGATION_BEHAVIOR_EXTRACT;
import static datadog.trace.api.datastreams.PathwayContext.PROPAGATION_KEY_BASE64;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.activeSpan;
import static java.util.Arrays.asList;
import static java.util.concurrent.CompletableFuture.completedFuture;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.context.ContextScope;
import datadog.metrics.api.Histograms;
import datadog.metrics.impl.DDSketchHistograms;
import datadog.trace.agent.test.AbstractInstrumentationTest;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.core.datastreams.StatsGroup;
import datadog.trace.test.junit.utils.config.WithConfig;
import datadog.trace.test.util.PollingConditions;
import java.lang.reflect.Proxy;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Iterator;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import org.apache.pulsar.client.api.Consumer;
import org.apache.pulsar.client.api.Message;
import org.apache.pulsar.client.api.Messages;
import org.apache.pulsar.client.api.Schema;
import org.apache.pulsar.client.impl.BatchMessageIdImpl;
import org.apache.pulsar.client.impl.ClientCnx;
import org.apache.pulsar.client.impl.MessageIdImpl;
import org.apache.pulsar.client.impl.MessageImpl;
import org.apache.pulsar.client.impl.conf.ConsumerConfigurationData;
import org.apache.pulsar.common.api.proto.MessageMetadata;
import org.apache.pulsar.common.api.proto.SingleMessageMetadata;
import org.apache.pulsar.shade.io.netty.buffer.Unpooled;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

@WithConfig(key = DATA_STREAMS_ENABLED, value = "true")
@WithConfig(key = "trace.pulsar.analytics.enabled", value = "true")
@WithConfig(key = "trace.pulsar.analytics.sample-rate", value = "0.25")
class PulsarDataStreamsForkedTest extends AbstractInstrumentationTest {
  private static final String SUBSCRIPTION = "warehouse";
  private static final String BROKER = "pulsar://localhost:6650";
  private static final int TIMEOUT_SECONDS = 5;
  private static final double SKETCH_ERROR = 0.01;

  @BeforeAll
  static void useDDSketch() {
    Histograms.register(DDSketchHistograms.FACTORY);
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void nearLimitSendKeepsBodyAndHeadersWithoutAdvancingPathway(boolean largeBody) {
    String topic = "limited";
    MessageMetadata metadata =
        new MessageMetadata()
            .setProducerName("producer")
            .setSequenceId(1)
            .setPublishTime(System.currentTimeMillis());
    String value = largeBody ? "preserved" : new String(new char[2048]).replace('\0', '界');
    metadata.addProperty().setKey("application").setValue(value);
    if (!largeBody) {
      metadata.addProperty().setKey(PROPAGATION_KEY_BASE64).setValue("forwarded");
    }
    // Leave space for the tracing headers, but not for an additional SDK metadata reserve.
    int payload = ClientCnx.getMaxMessageSize() - metadata.getSerializedSize() - 768;
    MessageImpl<byte[]> message =
        MessageImpl.create(metadata, ByteBuffer.allocate(payload), Schema.BYTES, topic);
    ContextScope scope = ProducerDecorator.start(PulsarRequest.create(message));
    AgentSpan send = AgentSpan.fromScope(scope);
    try {
      MessageMetadata wire = message.getMessageBuilder();
      assertTrue((long) wire.getSerializedSize() + message.size() <= ClientCnx.getMaxMessageSize());
      assertEquals(value, wire.getPropertyAt(0).getValue());
      assertTrue(
          wire.getPropertiesList().stream().anyMatch(p -> "x-datadog-trace-id".equals(p.getKey())));
      assertEquals(
          largeBody ? null : "forwarded",
          wire.getPropertiesList().stream()
              .filter(p -> PROPAGATION_KEY_BASE64.equals(p.getKey()))
              .map(p -> p.getValue())
              .findFirst()
              .orElse(null));
      assertEquals(0, send.spanContext().getPathwayContext().getHash());
    } finally {
      scope.close();
      send.finish();
    }
    publish("after-limit", 16);
    new PollingConditions(TIMEOUT_SECONDS).eventually(() -> group("after-limit", "out"));
    assertTrue(
        dsmWriter.getGroups().stream()
            .noneMatch(
                g -> g.getTags().hasAllTags(new String[] {"type:pulsar", "topic:" + topic})));
  }

  @Test
  void analyticsRateReachesProducerConsumerAndListener() throws Exception {
    Message<byte[]> record = publish("analytics", 32);
    new ConsumerData(BROKER, SUBSCRIPTION).observe(record);
    new MessageListenerWrapper<byte[]>((c, m) -> {}).received(consumer(), record);
    writer.waitForTraces(3);
    for (int index = 0; index < 3; index++) {
      assertEquals(0.25, writer.get(index).get(0).getTag(ANALYTICS_SAMPLE_RATE));
    }
  }

  @Test
  void batchedDeliveryUsesRecordPropertiesInsteadOfOuterMetadata() {
    String topic = "batched-record";
    MessageMetadata outer =
        new MessageMetadata().setNumMessagesInBatch(2).setPublishTime(System.currentTimeMillis());
    outer.addProperty().setKey("outer").setValue("ignored");
    SingleMessageMetadata record = new SingleMessageMetadata().setPayloadSize(12);
    record.addProperty().setKey("租户").setValue("上海🌐");
    MessageImpl<byte[]> message =
        MessageImpl.create(
            topic,
            new BatchMessageIdImpl(1, 1, 0, 0),
            outer,
            record,
            Unpooled.wrappedBuffer(new byte[12]),
            Optional.empty(),
            null,
            Schema.BYTES,
            0,
            false,
            0L);
    assertEquals("上海🌐", message.getProperty("租户"));
    new ConsumerData(BROKER, SUBSCRIPTION).observe(message);
    // 12 body bytes + 6 key bytes + 10 value bytes.
    new PollingConditions(TIMEOUT_SECONDS)
        .eventually(() ->
            assertEquals(28, group(topic, "in").getPayloadSize().getMinValue(), 28 * SKETCH_ERROR));
  }

  @Test
  void asyncBatchKeepsSeparatePathwaysAndSizes() {
    String first = "persistent://public/default/orders";
    String second = "persistent://public/default/payments";
    List<Message<byte[]>> messages = asList(publish(first, 128), publish(second, 1024));
    Messages<byte[]> batch =
        new Messages<byte[]>() {
          @Override
          public int size() {
            return messages.size();
          }

          @Override
          public Iterator<Message<byte[]>> iterator() {
            return messages.iterator();
          }
        };
    ConsumerData consumer = new ConsumerData(BROKER, SUBSCRIPTION);
    CompletableFuture<Messages<byte[]>> source = new CompletableFuture<>();
    assertSame(source, consumer.observe(source));
    source.complete(batch);
    assertSame(batch, source.join());
    new PollingConditions(TIMEOUT_SECONDS)
        .eventually(() -> {
          assertLinked(first, messages.get(0));
          assertLinked(second, messages.get(1));
        });
  }

  @Test
  void pooledReceivesAreObservedBeforeImmediateRelease() {
    ConsumerData consumer = new ConsumerData(BROKER, SUBSCRIPTION);
    CompletableFuture<Message<byte[]>> single = new CompletableFuture<>();
    CompletableFuture<Void> released =
        consumer.observeAsync(single, true).thenAccept(Message::release);
    single.complete(pooledMessage("pooled-single"));
    released.join();

    List<Message<byte[]>> records =
        asList(pooledMessage("pooled-first"), pooledMessage("pooled-second"));
    Messages<byte[]> batch =
        new Messages<byte[]>() {
          @Override
          public int size() {
            return records.size();
          }

          @Override
          public Iterator<Message<byte[]>> iterator() {
            return records.iterator();
          }
        };
    CompletableFuture<Messages<byte[]>> source = new CompletableFuture<>();
    CompletableFuture<Void> allReleased =
        consumer
            .observeAsync(source, true)
            .thenAccept(messages -> messages.forEach(Message::release));
    source.complete(batch);
    allReleased.join();
    new PollingConditions(TIMEOUT_SECONDS)
        .eventually(() -> {
          group("pooled-single", "in");
          group("pooled-first", "in");
          group("pooled-second", "in");
        });
  }

  private static Message<byte[]> pooledMessage(String topic) {
    return MessageImpl.create(
        topic,
        new MessageIdImpl(1, 1, 0),
        new MessageMetadata().setPublishTime(System.currentTimeMillis()),
        Unpooled.wrappedBuffer(new byte[100]),
        Optional.empty(),
        null,
        Schema.BYTES,
        0,
        true,
        0L);
  }

  @Test
  void forwardedRecordsReplaceEveryPathwayRegardlessOfCasingAndOrder() {
    String upstream = publish("upstream", 32).getProperty(PROPAGATION_KEY_BASE64);
    for (String topic : asList("mixed-first", "mixed-last")) {
      MessageMetadata metadata = new MessageMetadata().setPublishTime(System.currentTimeMillis());
      String mixed = "DD-Pathway-Ctx-Base64";
      metadata
          .addProperty()
          .setKey(topic.equals("mixed-first") ? mixed : PROPAGATION_KEY_BASE64)
          .setValue(upstream);
      metadata.addProperty().setKey(PROPAGATION_KEY_BASE64).setValue(upstream);
      metadata
          .addProperty()
          .setKey(topic.equals("mixed-last") ? mixed : PROPAGATION_KEY_BASE64)
          .setValue(upstream);
      MessageImpl<byte[]> message =
          MessageImpl.create(metadata, ByteBuffer.allocate(32), Schema.BYTES, topic);
      ContextScope scope = ProducerDecorator.start(PulsarRequest.create(message));
      AgentSpan span = AgentSpan.fromScope(scope);
      scope.close();
      span.finish();
      MessageMetadata wire = message.getMessageBuilder();
      Message<byte[]> received =
          MessageImpl.create(wire, ByteBuffer.allocate(32), Schema.BYTES, topic);
      String fresh = received.getProperty(PROPAGATION_KEY_BASE64);
      assertNotNull(fresh);
      assertNotEquals(upstream, fresh);
      assertTrue(
          wire.getPropertiesList().stream()
              .filter(p -> PROPAGATION_KEY_BASE64.equalsIgnoreCase(p.getKey()))
              .allMatch(
                  p -> PROPAGATION_KEY_BASE64.equals(p.getKey()) && fresh.equals(p.getValue())));
      new ConsumerData(BROKER, SUBSCRIPTION).observe(received);
      new PollingConditions(TIMEOUT_SECONDS).eventually(() -> assertLinked(topic, received));
    }
  }

  @Test
  @WithConfig(key = TRACE_PROPAGATION_BEHAVIOR_EXTRACT, value = "restart")
  void restartedTracePreservesReceivePathway() {
    Message<byte[]> message = publish("restart", 64);
    new ConsumerData(BROKER, SUBSCRIPTION).observe(message);
    new PollingConditions(TIMEOUT_SECONDS).eventually(() -> assertLinked("restart", message));
  }

  @Test
  @WithConfig(key = TRACE_PROPAGATION_BEHAVIOR_EXTRACT, value = "ignore")
  void ignoredTracePreservesListenerAndForwardedPathways() {
    Message<byte[]> message = publish("ignore", 64);
    ConsumerConfigurationData<byte[]> config = new ConsumerConfigurationData<>();
    config.setMessageListener((c, m) -> publish("forwarded", 64));
    config.getMessageListener().received(consumer(), message);
    new PollingConditions(TIMEOUT_SECONDS)
        .eventually(() -> {
          assertLinked("ignore", message);
          assertEquals(group("ignore", "in").getHash(), group("forwarded", "out").getParentHash());
        });
  }

  @Test
  void singleReceiveOnlyCountsActualDeliveries() {
    String topic = "single";
    ConsumerData consumer = new ConsumerData(BROKER, SUBSCRIPTION);
    Message<byte[]> message = publish(topic, 256);
    consumer.observe(completedFuture(null));
    CompletableFuture<Message<byte[]>> cancelled = new CompletableFuture<>();
    consumer.observe(cancelled);
    cancelled.cancel(false);
    assertSame(message, consumer.observe(completedFuture(message)).join());
    new PollingConditions(TIMEOUT_SECONDS).eventually(() -> assertLinked(topic, message));
  }

  @Test
  void listenerKeepsBusinessFailureWhenExceptionInspectionFails() {
    RuntimeException business =
        new IllegalArgumentException("rejected") {
          @Override
          public Throwable getCause() {
            throw new IllegalStateException("cannot inspect exception");
          }
        };
    ConsumerConfigurationData<byte[]> config = new ConsumerConfigurationData<>();
    config.setMessageListener((c, m) -> {
      throw business;
    });
    Message<byte[]> orphan =
        MessageImpl.create(new MessageMetadata(), ByteBuffer.allocate(12), Schema.BYTES, "error");
    assertSame(
        business,
        assertThrows(
            RuntimeException.class,
            () -> config.getMessageListener().received(consumer(), orphan)));
    assertNull(activeSpan());
  }

  @Test
  void listenerUsesPublishTimeWithoutUpstreamAndPreservesException() {
    String topic = "orphan";
    MessageMetadata metadata =
        new MessageMetadata().setPublishTime(System.currentTimeMillis() - 2000);
    Message<byte[]> message =
        MessageImpl.create(metadata, ByteBuffer.allocate(12), Schema.BYTES, topic);
    ConsumerConfigurationData<byte[]> config = new ConsumerConfigurationData<>();
    RuntimeException expected = new IllegalStateException("rejected");
    config.setMessageListener((c, m) -> {
      assertNotNull(activeSpan());
      assertSame(message, m);
      throw expected;
    });
    assertSame(
        expected,
        assertThrows(
            IllegalStateException.class,
            () -> config.getMessageListener().received(consumer(), message)));
    assertNull(activeSpan());
    new PollingConditions(TIMEOUT_SECONDS)
        .eventually(() -> {
          StatsGroup received = group(topic, "in");
          assertEquals(0, received.getParentHash());
          assertTrue(received.getEdgeLatency().getMinValue() > 1);
        });
  }

  @SuppressWarnings("unchecked")
  private static Consumer<byte[]> consumer() {
    return (Consumer<byte[]>)
        Proxy.newProxyInstance(
            PulsarDataStreamsForkedTest.class.getClassLoader(),
            new Class<?>[] {Consumer.class},
            (proxy, method, args) ->
                "getSubscription".equals(method.getName()) ? SUBSCRIPTION : null);
  }

  private static Message<byte[]> publish(String topic, int size) {
    MessageMetadata metadata = new MessageMetadata().setPublishTime(System.currentTimeMillis());
    metadata.addProperty().setKey("application").setValue("preserved");
    metadata.addProperty().setKey("租户").setValue("北区🌐");
    metadata.addProperty().setKey(PROPAGATION_KEY_BASE64).setValue("stale");
    MessageImpl<byte[]> msg =
        MessageImpl.create(metadata, ByteBuffer.allocate(size), Schema.BYTES, topic);
    ContextScope scope =
        ProducerDecorator.start(PulsarRequest.create(msg, ProducerData.create(BROKER, topic)));
    AgentSpan send = AgentSpan.fromScope(scope);
    scope.close();
    send.finish();
    MessageMetadata wire = msg.getMessageBuilder();
    assertEquals(
        1,
        wire.getPropertiesList().stream()
            .filter(p -> PROPAGATION_KEY_BASE64.equals(p.getKey()))
            .count());
    Message<byte[]> received =
        MessageImpl.create(wire, ByteBuffer.allocate(size), Schema.BYTES, topic);
    assertNotNull(received.getProperty(PROPAGATION_KEY_BASE64));
    assertNotEquals("stale", received.getProperty(PROPAGATION_KEY_BASE64));
    assertEquals("preserved", received.getProperty("application"));
    return received;
  }

  private static void assertLinked(String topic, Message<byte[]> message) {
    long size =
        message.getData().length
            + ((MessageImpl<?>) message)
                .getMessageBuilder().getPropertiesList().stream()
                    .mapToLong(
                        kv -> (kv.getKey() + kv.getValue()).getBytes(StandardCharsets.UTF_8).length)
                    .sum();
    StatsGroup outbound = group(topic, "out");
    StatsGroup inbound = group(topic, "in");
    assertNotEquals(0, outbound.getHash());
    assertEquals(outbound.getHash(), inbound.getParentHash());
    assertEquals(size, outbound.getPayloadSize().getMinValue(), size * SKETCH_ERROR);
    assertEquals(size, inbound.getPayloadSize().getMinValue(), size * SKETCH_ERROR);
  }

  private static StatsGroup group(String topic, String direction) {
    List<StatsGroup> groups =
        dsmWriter.getGroups().stream()
            .filter(g ->
                g.getTags()
                    .hasAllTags(
                        new String[] {"type:pulsar", "topic:" + topic, "direction:" + direction}))
            .collect(java.util.stream.Collectors.toList());
    assertEquals(1, groups.size());
    StatsGroup group = groups.get(0);
    assertEquals(1, group.getPathwayLatency().getCount());
    if ("in".equals(direction)) {
      assertEquals("group:" + SUBSCRIPTION, group.getTags().getGroup());
    }
    return group;
  }
}
