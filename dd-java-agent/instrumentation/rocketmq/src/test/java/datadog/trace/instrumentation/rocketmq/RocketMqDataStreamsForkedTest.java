package datadog.trace.instrumentation.rocketmq;

import static datadog.trace.api.datastreams.PathwayContext.PROPAGATION_KEY_BASE64;
import static datadog.trace.bootstrap.instrumentation.api.Java8BytecodeBridge.spanFromScope;
import static datadog.trace.instrumentation.rocketmq.RocketMqDecorator.CONSUMER_DECORATE;
import static datadog.trace.instrumentation.rocketmq.RocketMqDecorator.PRODUCER_DECORATE;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.context.ContextScope;
import datadog.metrics.api.Histograms;
import datadog.metrics.impl.DDSketchHistograms;
import datadog.trace.agent.test.AbstractInstrumentationTest;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.core.datastreams.StatsGroup;
import datadog.trace.test.junit.utils.config.WithConfig;
import datadog.trace.test.util.PollingConditions;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.stream.Stream;
import org.apache.rocketmq.client.hook.ConsumeMessageContext;
import org.apache.rocketmq.client.hook.SendMessageContext;
import org.apache.rocketmq.client.producer.DefaultMQProducer;
import org.apache.rocketmq.common.message.Message;
import org.apache.rocketmq.common.message.MessageAccessor;
import org.apache.rocketmq.common.message.MessageBatch;
import org.apache.rocketmq.common.message.MessageDecoder;
import org.apache.rocketmq.common.message.MessageExt;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

@WithConfig(key = "data.streams.enabled", value = "true")
class RocketMqDataStreamsForkedTest extends AbstractInstrumentationTest {
  @BeforeAll
  static void useDDSketch() {
    Histograms.register(DDSketchHistograms.FACTORY);
  }

  @Test
  void preservesOriginalSizeAndPathwayAcrossRetries() throws Exception {
    Message message = new Message("compressed", new byte[8192]);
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
      MessageAccessor.setProperties(received, new HashMap<>(message.getProperties()));
    } finally {
      state.close();
    }
    assertNull(message.getProperty(PROPAGATION_KEY_BASE64));
    received.setTopic("compressed");
    received.setBody(new byte[8192]);
    MessageExt orphan = new MessageExt();
    orphan.setBody(new byte[12]);
    orphan.setTopic("compressed");
    orphan.setBornTimestamp(System.currentTimeMillis() - 2000);
    consume(received, orphan);
    new PollingConditions(5)
        .eventually(() -> {
          assertEquals(1, count("compressed", "out"));
          assertEquals(2, count("compressed", "in"));
          StatsGroup produced = groups("compressed", "out").findFirst().get();
          assertEquals(8192, produced.getPayloadSize().getMaxValue(), 82);
          assertNotEquals(0, produced.getHash());
          assertTrue(
              groups("compressed", "in")
                  .anyMatch(g ->
                      g.getParentHash() == produced.getHash()
                          && g.getPayloadSize().getMinValue() > 8000));
          assertTrue(
              groups("compressed", "in")
                  .anyMatch(g -> g.getParentHash() == 0 && g.getEdgeLatency().getMinValue() > 1));
        });
  }

  @Test
  void batchEncodesEachChildAndSkipsEnvelope() throws Exception {
    Message first = new Message("orders", new byte[24]);
    Message second = new Message("orders", new byte[128]);
    Method batch = DefaultMQProducer.class.getDeclaredMethod("batch", Collection.class);
    batch.setAccessible(true);
    MessageBatch envelope =
        (MessageBatch)
            batch.invoke(new DefaultMQProducer("producer"), Arrays.asList(first, second));
    List<Message> decoded = MessageDecoder.decodeMessages(ByteBuffer.wrap(envelope.getBody()));
    assertEquals(2, decoded.size());
    for (Message message : decoded) assertNotNull(message.getProperty(PROPAGATION_KEY_BASE64));
    assertNull(first.getProperty(PROPAGATION_KEY_BASE64));
    assertNull(second.getProperty(PROPAGATION_KEY_BASE64));
    send(envelope);
    new PollingConditions(5).eventually(() -> assertEquals(2, count("orders", "out")));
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
    context.setMsgList(Arrays.asList(messages));
    ContextScope scope = CONSUMER_DECORATE.start(context);
    AgentSpan span = spanFromScope(scope);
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
