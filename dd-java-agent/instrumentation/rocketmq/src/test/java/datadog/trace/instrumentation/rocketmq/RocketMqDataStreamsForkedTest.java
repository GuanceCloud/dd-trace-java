package datadog.trace.instrumentation.rocketmq;

import static datadog.trace.api.config.GeneralConfig.DATA_STREAMS_ENABLED;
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

import datadog.context.ContextScope;
import datadog.metrics.api.Histograms;
import datadog.metrics.impl.DDSketchHistograms;
import datadog.trace.agent.test.AbstractInstrumentationTest;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.core.datastreams.StatsGroup;
import datadog.trace.test.junit.utils.config.WithConfig;
import datadog.trace.test.util.PollingConditions;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.stream.Stream;
import org.apache.rocketmq.client.hook.ConsumeMessageContext;
import org.apache.rocketmq.client.hook.SendMessageContext;
import org.apache.rocketmq.client.producer.DefaultMQProducer;
import org.apache.rocketmq.common.message.Message;
import org.apache.rocketmq.common.message.MessageBatch;
import org.apache.rocketmq.common.message.MessageDecoder;
import org.apache.rocketmq.common.message.MessageExt;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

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
    received.setTopic("compressed");
    received.setBody(new byte[size]);
    MessageExt orphan = new MessageExt();
    orphan.setBody(new byte[12]);
    orphan.setTopic("compressed");
    orphan.setBornTimestamp(System.currentTimeMillis() - 2000);
    MessageExt other = new MessageExt();
    other.setTopic("upstream");
    other.setBody(new byte[16]);
    send(other);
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
              size, produced.getPayloadSize().getMaxValue(), size * DDSKETCH_RELATIVE_ERROR);
          assertNotEquals(0, produced.getHash());
          StatsGroup linked =
              groups("compressed", "in")
                  .filter(g -> g.getParentHash() == produced.getHash())
                  .findFirst()
                  .get();
          assertEquals(size, linked.getPayloadSize().getMinValue(), size * DDSKETCH_RELATIVE_ERROR);
          StatsGroup orphaned =
              groups("compressed", "in").filter(g -> g.getParentHash() == 0).findFirst().get();
          assertTrue(orphaned.getEdgeLatency().getMinValue() > 1);
        });
  }

  @Test
  void batchEncodesEachChildAndSkipsEnvelope() throws Exception {
    Message first = new Message("orders", new byte[24]);
    Message second = new Message("orders", new byte[128]);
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

    MessageBatch envelope = (MessageBatch) batch.invoke(producer, asList(first, second));
    List<Message> decoded = MessageDecoder.decodeMessages(ByteBuffer.wrap(envelope.getBody()));
    assertEquals(2, decoded.size());
    for (Message message : decoded) {
      assertNotNull(message.getProperty(PROPAGATION_KEY_BASE64));
    }
    assertNull(first.getProperty(PROPAGATION_KEY_BASE64));
    assertNull(second.getProperty(PROPAGATION_KEY_BASE64));
    // A second, standalone encode must not record another send.
    envelope.encode();
    send(envelope);
    new PollingConditions(TIMEOUT_SECONDS)
        .eventually(() -> assertEquals(2, count("orders", "out")));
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
