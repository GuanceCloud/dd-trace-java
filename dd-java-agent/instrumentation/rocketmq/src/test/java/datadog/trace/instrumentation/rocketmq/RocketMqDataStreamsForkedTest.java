package datadog.trace.instrumentation.rocketmq;

import static datadog.trace.agent.test.utils.TestContextStores.testContextStore;
import static datadog.trace.api.config.GeneralConfig.DATA_STREAMS_ENABLED;
import static datadog.trace.api.config.TracerConfig.TRACE_PROPAGATION_BEHAVIOR_EXTRACT;
import static datadog.trace.api.datastreams.PathwayContext.PROPAGATION_KEY_BASE64;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.activateSpan;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.startSpan;
import static datadog.trace.instrumentation.rocketmq.RocketMqDecorator.CONSUMER_DECORATE;
import static datadog.trace.instrumentation.rocketmq.RocketMqDecorator.PRODUCER_DECORATE;
import static java.util.Arrays.asList;
import static java.util.Collections.singletonMap;
import static org.apache.rocketmq.client.Validators.checkMessage;
import static org.apache.rocketmq.common.message.MessageAccessor.setProperties;
import static org.apache.rocketmq.common.message.MessageClientIDSetter.setUniqID;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import datadog.context.ContextScope;
import datadog.metrics.api.Histograms;
import datadog.metrics.impl.DDSketchHistograms;
import datadog.trace.agent.test.AbstractInstrumentationTest;
import datadog.trace.api.Config;
import datadog.trace.api.TracePropagationBehaviorExtract;
import datadog.trace.api.datastreams.DataStreamsContext;
import datadog.trace.api.datastreams.DataStreamsTags;
import datadog.trace.api.datastreams.PathwayContext;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.core.datastreams.StatsGroup;
import datadog.trace.test.junit.utils.config.WithConfig;
import datadog.trace.test.util.PollingConditions;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.stream.Stream;
import org.apache.rocketmq.client.hook.ConsumeMessageContext;
import org.apache.rocketmq.client.hook.SendMessageContext;
import org.apache.rocketmq.client.hook.SendMessageHook;
import org.apache.rocketmq.client.impl.MQClientAPIImpl;
import org.apache.rocketmq.client.impl.factory.MQClientInstance;
import org.apache.rocketmq.client.impl.producer.DefaultMQProducerImpl;
import org.apache.rocketmq.client.impl.producer.TopicPublishInfo;
import org.apache.rocketmq.client.producer.DefaultMQProducer;
import org.apache.rocketmq.client.producer.SendResult;
import org.apache.rocketmq.client.producer.SendStatus;
import org.apache.rocketmq.common.ServiceState;
import org.apache.rocketmq.common.message.Message;
import org.apache.rocketmq.common.message.MessageBatch;
import org.apache.rocketmq.common.message.MessageDecoder;
import org.apache.rocketmq.common.message.MessageExt;
import org.apache.rocketmq.common.message.MessageQueue;
import org.apache.rocketmq.remoting.exception.RemotingConnectException;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

@WithConfig(key = DATA_STREAMS_ENABLED, value = "true")
class RocketMqDataStreamsForkedTest extends AbstractInstrumentationTest {
  private static final double DDSKETCH_RELATIVE_ERROR = 0.01;
  private static final int TIMEOUT_SECONDS = 5;

  @BeforeAll
  static void useDDSketch() {
    Histograms.register(DDSketchHistograms.FACTORY);
  }

  @Test
  void preservesOriginalSizeAndPathwayAcrossRetries() throws Exception {
    int size = 8 << 10;
    Message message = new Message("compressed", new byte[size]);
    message.putUserProperty("租户", "东区🌐");
    RocketMqSendState state = RocketMqSendState.enter(message);
    MessageExt received = new MessageExt();
    try {
      message.setBody(new byte[32]);
      send(message);
      String pathway = message.getProperty(PROPAGATION_KEY_BASE64);
      assertNotNull(pathway);
      assertNull(RocketMqSendState.enter(message));
      send(message);
      assertEquals(pathway, message.getProperty(PROPAGATION_KEY_BASE64));
      setProperties(received, new HashMap<>(message.getProperties()));
    } finally {
      state.close();
    }
    assertNull(message.getProperty(PROPAGATION_KEY_BASE64));
    long expected = size + propertyBytes(received) - 2L * received.getProperties().size();
    received.setTopic("compressed");
    received.setBody(new byte[size]);
    MessageExt orphan = new MessageExt();
    orphan.setBody(new byte[12]);
    orphan.setTopic("compressed");
    orphan.setBornTimestamp(System.currentTimeMillis() - 2000);
    MessageExt other = forwarded("upstream");
    other.setTopic("compressed");
    consume(received, orphan, other);
    new PollingConditions(TIMEOUT_SECONDS)
        .eventually(() -> {
          assertEquals(1, count("compressed", "out"));
          assertEquals(3, count("compressed", "in"));
          long upstreamHash = groups("upstream", "out").findFirst().get().getHash();
          assertNotEquals(0, upstreamHash);
          assertTrue(groups("compressed", "in").anyMatch(g -> g.getParentHash() == upstreamHash));
          StatsGroup produced = groups("compressed", "out").findFirst().get();
          assertEquals(
              expected,
              produced.getPayloadSize().getMaxValue(),
              expected * DDSKETCH_RELATIVE_ERROR);
          assertNotEquals(0, produced.getHash());
          StatsGroup linked =
              groups("compressed", "in")
                  .filter(g -> g.getParentHash() == produced.getHash())
                  .findFirst()
                  .get();
          assertEquals(
              expected, linked.getPayloadSize().getMinValue(), expected * DDSKETCH_RELATIVE_ERROR);
          StatsGroup orphaned =
              groups("compressed", "in").filter(g -> g.getParentHash() == 0).findFirst().get();
          assertTrue(orphaned.getEdgeLatency().getMinValue() > 1);
        });
  }

  @Test
  void sdkRetriesReuseOneCheckpointAndRestoreForwardedProperties() throws Exception {
    DefaultMQProducer producer = new DefaultMQProducer("retry");
    MQClientAPIImpl transport = connect(producer, "retry");
    List<String> headers = new ArrayList<>();
    Message message = new Message("retry", new byte[64]);
    message.putUserProperty("DD-Pathway-Ctx-Base64", "old");
    when(transport.sendMessage(any(), any(), any(), any(), anyLong(), any(), any(), any()))
        .thenAnswer(invocation -> {
          Message attempt = invocation.getArgument(2);
          assertNull(attempt.getProperty("DD-Pathway-Ctx-Base64"));
          headers.add(attempt.getProperty(PROPAGATION_KEY_BASE64));
          if (headers.size() == 1) {
            throw new RemotingConnectException("retry");
          }
          SendResult result = new SendResult();
          result.setSendStatus(SendStatus.SEND_OK);
          return result;
        });
    assertEquals(SendStatus.SEND_OK, producer.send(message).getSendStatus());
    assertEquals(2, headers.size());
    assertNotNull(headers.get(0));
    assertEquals(headers.get(0), headers.get(1));
    assertEquals("old", message.getProperty("DD-Pathway-Ctx-Base64"));
    assertNull(message.getProperty(PROPAGATION_KEY_BASE64));
    new PollingConditions(TIMEOUT_SECONDS).eventually(() -> assertEquals(1, count("retry", "out")));
  }

  private static MQClientAPIImpl connect(DefaultMQProducer producer, String topic)
      throws Exception {
    producer.setRetryTimesWhenSendFailed(1);
    DefaultMQProducerImpl impl = producer.getDefaultMQProducerImpl();
    MQClientInstance client = mock(MQClientInstance.class);
    MQClientAPIImpl transport = mock(MQClientAPIImpl.class);
    when(client.getClientConfig()).thenReturn(producer);
    when(client.findBrokerAddressInPublish(any())).thenReturn("127.0.0.1:10911");
    when(client.getMQClientAPIImpl()).thenReturn(transport);
    setProducerField(impl, "mQClientFactory", client);
    setProducerField(impl, "serviceState", ServiceState.RUNNING);
    TopicPublishInfo route = new TopicPublishInfo();
    route.setMessageQueueList(
        asList(new MessageQueue(topic, "a", 0), new MessageQueue(topic, "b", 0)));
    impl.updateTopicPublishInfo(topic, route);
    impl.registerSendMessageHook(
        RocketMqHook.buildSendHook(testContextStore(SendMessageContext.class, AgentSpan.class)));
    return transport;
  }

  private static int propertyBytes(Message message) {
    return MessageDecoder.messageProperties2String(message.getProperties())
        .getBytes(StandardCharsets.UTF_8)
        .length;
  }

  @ParameterizedTest
  @ValueSource(ints = {0, 4096})
  void batchReservesBrokerMergedPropertiesBeforePublishingAnyCheckpoint(int extraBytes)
      throws Exception {
    String topic = "merged";
    DefaultMQProducer producer = new DefaultMQProducer("producer");
    if (extraBytes > 0) {
      SendMessageHook extra = mock(SendMessageHook.class);
      doAnswer(
              call -> {
                SendMessageContext context = call.getArgument(0);
                context
                    .getMessage()
                    .putUserProperty(
                        "large-header", new String(new char[extraBytes]).replace('\0', 'x'));
                return null;
              })
          .when(extra)
          .sendMessageBefore(any());
      producer.getDefaultMQProducerImpl().registerSendMessageHook(extra);
    }
    MQClientAPIImpl transport = connect(producer, topic);
    Message first = new Message(topic, new byte[16]);
    Message second = new Message(topic, new byte[16]);
    setUniqID(first);
    setUniqID(second);
    // Leave room for the SDK ID and the actual trace envelope before broker fields are added.
    int businessBytes = Short.MAX_VALUE - 768 - extraBytes;
    String business = new String(new char[businessBytes / 3]).replace('\0', '界');
    second.putUserProperty("K", business);
    byte[] original = MessageBatch.generateFromList(asList(first, second)).encode();
    when(transport.sendMessage(any(), any(), any(), any(), anyLong(), any(), any(), any()))
        .thenAnswer(invocation -> {
          MessageBatch batch = invocation.getArgument(2);
          assertNotNull(batch.getProperty("x-datadog-trace-id"));
          List<Message> children = MessageDecoder.decodeMessages(ByteBuffer.wrap(batch.getBody()));
          assertEquals(business, children.get(1).getProperty("K"));
          int merged = propertyBytes(batch) + propertyBytes(children.get(1));
          assertTrue(merged <= Short.MAX_VALUE, "merged bytes = " + merged);
          assertArrayEquals(original, batch.getBody());
          assertNull(children.get(0).getProperty(PROPAGATION_KEY_BASE64));
          assertNull(children.get(1).getProperty(PROPAGATION_KEY_BASE64));
          SendResult result = new SendResult();
          result.setSendStatus(SendStatus.SEND_OK);
          return result;
        });
    producer.send(asList(first, second));
    forwarded("barrier");
    new PollingConditions(TIMEOUT_SECONDS)
        .eventually(() -> assertEquals(1, count("barrier", "out")));
    assertEquals(0, count(topic, "out"));
  }

  @Test
  void batchKeepsInPlaceChangesMadeByEarlierSendHooks() throws Exception {
    String topic = "redacted";
    DefaultMQProducer producer = new DefaultMQProducer("producer");
    SendMessageHook redact = mock(SendMessageHook.class);
    doAnswer(
            call -> {
              SendMessageContext context = call.getArgument(0);
              byte[] bytes = context.getMessage().getBody();
              // The first record's body follows five ints in the classic SDK batch format.
              bytes[5 * Integer.BYTES] = 0;
              return null;
            })
        .when(redact)
        .sendMessageBefore(any());
    producer.getDefaultMQProducerImpl().registerSendMessageHook(redact);
    MQClientAPIImpl transport = connect(producer, topic);
    when(transport.sendMessage(any(), any(), any(), any(), anyLong(), any(), any(), any()))
        .thenAnswer(invocation -> {
          MessageBatch batch = invocation.getArgument(2);
          List<Message> children = MessageDecoder.decodeMessages(ByteBuffer.wrap(batch.getBody()));
          assertArrayEquals(new byte[] {0, 2}, children.get(0).getBody());
          assertNull(children.get(0).getProperty(PROPAGATION_KEY_BASE64));
          SendResult result = new SendResult();
          result.setSendStatus(SendStatus.SEND_OK);
          return result;
        });
    producer.send(asList(new Message(topic, new byte[] {1, 2}), new Message(topic, new byte[2])));
    forwarded("redaction-barrier");
    new PollingConditions(TIMEOUT_SECONDS)
        .eventually(() -> assertEquals(1, count("redaction-barrier", "out")));
    assertEquals(0, count(topic, "out"));
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void singleReservesBrokerSpaceAfterTraceInjectionAndPreservesForwardedKey(boolean growOnRetry)
      throws Exception {
    String topic = growOnRetry ? "near-limit-retry" : "near-limit";
    DefaultMQProducer producer = new DefaultMQProducer("producer");
    MQClientAPIImpl transport = connect(producer, topic);
    Message message = new Message(topic, new byte[16]);
    String business = new String(new char[10600]).replace('\0', '界');
    if (!growOnRetry) {
      message.putUserProperty("K", business);
    }
    message.putUserProperty("DD-Pathway-Ctx-Base64", "forwarded");
    List<Integer> attempts = new ArrayList<>();
    when(transport.sendMessage(any(), any(), any(), any(), anyLong(), any(), any(), any()))
        .thenAnswer(invocation -> {
          Message sent = invocation.getArgument(2);
          assertNotNull(sent.getProperty("x-datadog-trace-id"));
          assertTrue(propertyBytes(sent) <= Short.MAX_VALUE);
          if (growOnRetry && attempts.isEmpty()) {
            assertNotNull(sent.getProperty(PROPAGATION_KEY_BASE64));
            assertNull(sent.getProperty("DD-Pathway-Ctx-Base64"));
            sent.putUserProperty("K", business);
          } else {
            assertEquals(business, sent.getProperty("K"));
            assertEquals("forwarded", sent.getProperty("DD-Pathway-Ctx-Base64"));
            assertNull(sent.getProperty(PROPAGATION_KEY_BASE64));
          }
          attempts.add(propertyBytes(sent));
          if (attempts.size() == 1) {
            throw new RemotingConnectException("retry");
          }
          SendResult result = new SendResult();
          result.setSendStatus(SendStatus.SEND_OK);
          return result;
        });
    assertEquals(SendStatus.SEND_OK, producer.send(message).getSendStatus());
    assertEquals(2, attempts.size());
    assertEquals("forwarded", message.getProperty("DD-Pathway-Ctx-Base64"));
    String barrier = topic + "-barrier";
    forwarded(barrier);
    new PollingConditions(TIMEOUT_SECONDS)
        .eventually(() -> {
          assertEquals(1, count(barrier, "out"));
          assertEquals(growOnRetry ? 1 : 0, count(topic, "out"));
        });
  }

  private static void setProducerField(DefaultMQProducerImpl impl, String name, Object value)
      throws Exception {
    Field field = DefaultMQProducerImpl.class.getDeclaredField(name);
    field.setAccessible(true);
    field.set(impl, value);
  }

  @Test
  @WithConfig(key = TRACE_PROPAGATION_BEHAVIOR_EXTRACT, value = "restart")
  void restartKeepsBothMessagePathways() {
    assertEquals(
        TracePropagationBehaviorExtract.RESTART, Config.get().getTracePropagationBehaviorExtract());
    checkExtraction("restart");
  }

  @Test
  @WithConfig(key = TRACE_PROPAGATION_BEHAVIOR_EXTRACT, value = "ignore")
  void ignoreKeepsBothMessagePathways() {
    assertEquals(
        TracePropagationBehaviorExtract.IGNORE, Config.get().getTracePropagationBehaviorExtract());
    checkExtraction("ignore");
  }

  private static void checkExtraction(String topic) {
    MessageExt first = forwarded(topic);
    MessageExt second = forwarded(topic + "-other");
    second.setTopic(topic);
    consume(first, second);
    new PollingConditions(TIMEOUT_SECONDS)
        .eventually(() -> {
          long hash = groups(topic, "out").findFirst().get().getHash();
          long other = groups(topic + "-other", "out").findFirst().get().getHash();
          assertNotEquals(hash, other);
          assertEquals(2, count(topic, "in"));
          assertTrue(groups(topic, "in").anyMatch(g -> g.getParentHash() == hash));
          assertTrue(groups(topic, "in").anyMatch(g -> g.getParentHash() == other));
        });
  }

  private static MessageExt forwarded(String topic) {
    Message message = new Message(topic, new byte[16]);
    RocketMqSendState state = RocketMqSendState.enter(message);
    try {
      send(message);
      MessageExt result = new MessageExt();
      result.setTopic(topic);
      result.setBody(message.getBody());
      setProperties(result, new HashMap<>(message.getProperties()));
      return result;
    } finally {
      state.close();
    }
  }

  @Test
  void unownedSendLeavesForwardedHeadersAlone() {
    Message message = new Message("unowned", new byte[16]);
    message.putUserProperty("DD-Pathway-Ctx-Base64", "original");
    send(message);
    assertEquals("original", message.getProperty("DD-Pathway-Ctx-Base64"));
    assertNull(message.getProperty(PROPAGATION_KEY_BASE64));
  }

  @Test
  void listenerSendFollowsDeliveryInsteadOfAmbientPathway() {
    boolean previous = CONSUMER_DECORATE.ignore;
    try {
      CONSUMER_DECORATE.ignore = true;
      checkListener("same", "same");
      checkListener("different", "ambient");
    } finally {
      CONSUMER_DECORATE.ignore = previous;
    }
  }

  private static void checkListener(String topic, String ambientTopic) {
    ConsumeMessageContext context = new ConsumeMessageContext();
    context.setConsumerGroup("warehouse");
    context.setMsgList(asList(forwarded(topic)));
    AgentSpan parent = startSpan("test", "ambient");
    PathwayContext ambient = parent.spanContext().getPathwayContext();
    ambient.setCheckpoint(
        DataStreamsContext.create(
            DataStreamsTags.create("rocketmq", DataStreamsTags.Direction.OUTBOUND, ambientTopic),
            0,
            16),
        ambient::saveStats);
    long original = ambient.getHash();
    try (ContextScope ignored = activateSpan(parent)) {
      ContextScope receive = CONSUMER_DECORATE.start(context);
      AgentSpan consumer = AgentSpan.fromScope(receive);
      try {
        forwarded(topic + "-next");
      } finally {
        receive.close();
        consumer.finish();
      }
      assertEquals(original, ambient.getHash());
    } finally {
      parent.finish();
    }
    new PollingConditions(TIMEOUT_SECONDS)
        .eventually(() -> {
          StatsGroup delivery = groups(topic, "in").findFirst().get();
          long upstream = groups(topic, "out").findFirst().get().getHash();
          assertEquals(topic.equals(ambientTopic), upstream == original);
          assertEquals(upstream, delivery.getParentHash());
          assertEquals(
              delivery.getHash(), groups(topic + "-next", "out").findFirst().get().getParentHash());
        });
  }

  @Test
  void batchEncodesEachChildAndSkipsEnvelope() throws Exception {
    Message first = new Message("orders", new byte[24]);
    Message second = new Message("orders", new byte[128]);
    second.putUserProperty("DD-Pathway-Ctx-Base64", "upstream");
    Method batch = DefaultMQProducer.class.getDeclaredMethod("batch", Collection.class);
    batch.setAccessible(true);
    DefaultMQProducer producer = new DefaultMQProducer("producer");
    Message invalid = new Message("other", new byte[12]);
    setProperties(invalid, singletonMap(PROPAGATION_KEY_BASE64, "original"));
    AgentSpan parent = startSpan("test", "parent");
    try (ContextScope ignored = activateSpan(parent)) {
      long before = parent.spanContext().getPathwayContext().getHash();
      assertThrows(
          InvocationTargetException.class, () -> batch.invoke(producer, asList(first, invalid)));
      assertEquals(before, parent.spanContext().getPathwayContext().getHash());
    } finally {
      parent.finish();
    }
    assertNull(first.getProperty(PROPAGATION_KEY_BASE64));
    assertEquals("original", invalid.getProperty(PROPAGATION_KEY_BASE64));

    MQClientAPIImpl transport = connect(producer, "orders");
    List<byte[]> bodies = new ArrayList<>();
    List<Integer> envelopeSizes = new ArrayList<>();
    when(transport.sendMessage(any(), any(), any(), any(), anyLong(), any(), any(), any()))
        .thenAnswer(invocation -> {
          MessageBatch sent = invocation.getArgument(2);
          bodies.add(sent.getBody());
          envelopeSizes.add(propertyBytes(sent) - 2 * sent.getProperties().size());
          if (bodies.size() == 1) {
            throw new RemotingConnectException("retry");
          }
          SendResult result = new SendResult();
          result.setSendStatus(SendStatus.SEND_OK);
          return result;
        });
    producer.send(asList(first, second));
    assertEquals(2, bodies.size());
    assertArrayEquals(bodies.get(0), bodies.get(1));
    List<Message> decoded = MessageDecoder.decodeMessages(ByteBuffer.wrap(bodies.get(0)));
    assertEquals(2, decoded.size());
    long expected = 0;
    for (Message message : decoded) {
      expected +=
          message.getBody().length
              + propertyBytes(message)
              - 2L * message.getProperties().size()
              + envelopeSizes.get(0);
      assertNotNull(message.getProperty(PROPAGATION_KEY_BASE64));
      assertNull(message.getProperty("DD-Pathway-Ctx-Base64"));
    }
    assertNull(first.getProperty(PROPAGATION_KEY_BASE64));
    assertNull(second.getProperty(PROPAGATION_KEY_BASE64));
    assertEquals("upstream", second.getProperty("DD-Pathway-Ctx-Base64"));
    // A second, standalone encode must not record another send.
    MessageBatch.generateFromList(asList(first, second)).encode();
    new PollingConditions(TIMEOUT_SECONDS)
        .eventually(() -> assertEquals(2, count("orders", "out")));
    assertEquals(
        expected,
        groups("orders", "out")
            .mapToDouble(g ->
                g.getPayloadSize().getMaxValue()
                    + (g.getPayloadSize().getCount() == 2 ? g.getPayloadSize().getMinValue() : 0))
            .sum(),
        expected * DDSKETCH_RELATIVE_ERROR);
  }

  @Test
  void abortedBatchLeavesActivePathwayAndOriginalHeadersUntouched() throws Exception {
    AgentSpan parent = startSpan("test", "parent");
    try (ContextScope ignored = activateSpan(parent)) {
      Message first = new Message("abort", new byte[32]);
      Message second = new Message("abort", new byte[32]);
      second.putUserProperty("DD-Pathway-Ctx-Base64", "original");
      MessageBatch batch = MessageBatch.generateFromList(asList(first, second));
      long original = parent.spanContext().getPathwayContext().getHash();
      batch.setBody(batch.encode());
      assertNotNull(RocketMqSendState.prepareBatch(batch, 1 << 20));
      assertEquals(original, parent.spanContext().getPathwayContext().getHash());
      assertNull(first.getProperty(PROPAGATION_KEY_BASE64));
      assertNull(second.getProperty(PROPAGATION_KEY_BASE64));
      assertEquals("original", second.getProperty("DD-Pathway-Ctx-Base64"));
    } finally {
      parent.finish();
    }
  }

  @Test
  void batchSkipsPropagationWhenProducerLimitWouldBeExceeded() throws Exception {
    DefaultMQProducer producer = new DefaultMQProducer("producer");
    int size = (producer.getMaxMessageSize() - 180) / 2;
    assertUnmodified(
        producer, new Message("large", new byte[size]), new Message("large", new byte[size]));
    producer.setMaxMessageSize(2228);
    assertUnmodified(
        producer, new Message("custom", new byte[1024]), new Message("custom", new byte[1024]));
  }

  @Test
  void batchSkipsPropagationWhenUtf8PropertiesWouldOverflowShort() throws Exception {
    Message second = new Message("properties", new byte[32]);
    second.putUserProperty("key", new String(new char[10900]).replace('\0', '界'));
    assertUnmodified(
        new DefaultMQProducer("producer"), new Message("properties", new byte[32]), second);
  }

  private static void assertUnmodified(DefaultMQProducer producer, Message first, Message second)
      throws Exception {
    setUniqID(first);
    setUniqID(second);
    List<Message> messages = asList(first, second);
    byte[] original = MessageBatch.generateFromList(messages).encode();
    Method batch = DefaultMQProducer.class.getDeclaredMethod("batch", Collection.class);
    batch.setAccessible(true);
    AgentSpan parent = startSpan("test", "parent");
    try (ContextScope ignored = activateSpan(parent)) {
      long before = parent.spanContext().getPathwayContext().getHash();
      MessageBatch envelope = (MessageBatch) batch.invoke(producer, messages);
      checkMessage(envelope, producer);
      assertNull(RocketMqSendState.prepareBatch(envelope, producer.getMaxMessageSize()));
      assertArrayEquals(original, envelope.getBody());
      assertEquals(before, parent.spanContext().getPathwayContext().getHash());
      assertNull(first.getProperty(PROPAGATION_KEY_BASE64));
      assertNull(second.getProperty(PROPAGATION_KEY_BASE64));
    } finally {
      parent.finish();
    }
  }

  private static void send(Message message) {
    SendMessageContext context = new SendMessageContext();
    context.setMessage(message);
    AgentSpan span = PRODUCER_DECORATE.start(context);
    span.finish();
  }

  private static void consume(MessageExt... messages) {
    ConsumeMessageContext context = new ConsumeMessageContext();
    context.setConsumerGroup("warehouse");
    context.setMsgList(asList(messages));
    ContextScope scope = CONSUMER_DECORATE.start(context);
    AgentSpan span = AgentSpan.fromScope(scope);
    scope.close();
    span.finish();
  }

  private static Stream<StatsGroup> groups(String topic, String direction) {
    return dsmWriter.getGroups().stream()
        .filter(g ->
            g.getTags()
                .hasAllTags(
                    new String[] {"type:rocketmq", "topic:" + topic, "direction:" + direction}))
        .filter(g -> direction.equals("out") || "group:warehouse".equals(g.getTags().getGroup()));
  }

  private static double count(String topic, String direction) {
    return groups(topic, direction).mapToDouble(g -> g.getPathwayLatency().getCount()).sum();
  }
}
