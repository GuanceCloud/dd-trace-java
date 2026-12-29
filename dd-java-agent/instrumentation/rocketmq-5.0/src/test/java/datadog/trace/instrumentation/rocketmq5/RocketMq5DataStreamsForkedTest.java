package datadog.trace.instrumentation.rocketmq5;

import static datadog.trace.api.datastreams.PathwayContext.PROPAGATION_KEY_BASE64;
import static java.util.Collections.singleton;
import static java.util.Collections.singletonList;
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
import datadog.metrics.api.Histograms;
import datadog.metrics.impl.DDSketchHistograms;
import datadog.trace.agent.test.AbstractInstrumentationTest;
import datadog.trace.core.datastreams.StatsGroup;
import datadog.trace.test.junit.utils.config.WithConfig;
import datadog.trace.test.util.PollingConditions;
import java.time.Duration;
import java.util.stream.Stream;
import org.apache.rocketmq.client.apis.consumer.ConsumeResult;
import org.apache.rocketmq.client.apis.message.Message;
import org.apache.rocketmq.client.java.impl.consumer.ReceiveMessageResult;
import org.apache.rocketmq.client.java.impl.producer.ProducerSettings;
import org.apache.rocketmq.client.java.message.MessageBuilderImpl;
import org.apache.rocketmq.client.java.message.MessageViewImpl;
import org.apache.rocketmq.client.java.message.PublishingMessageImpl;
import org.apache.rocketmq.client.java.route.Endpoints;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

@WithConfig(key = "data.streams.enabled", value = "true")
class RocketMq5DataStreamsForkedTest extends AbstractInstrumentationTest {
  @BeforeAll
  static void useDDSketch() {
    Histograms.register(DDSketchHistograms.FACTORY);
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void checkpointAtPublishAndDelivery(boolean simple) throws Exception {
    String topic = simple ? "simple" : "push";
    Message message =
        new MessageBuilderImpl()
            .setTopic(topic)
            .setBody(new byte[256])
            .addProperty("application", "value")
            .build();
    assertFalse(message.getProperties().containsKey(PROPAGATION_KEY_BASE64));
    Endpoints endpoints = new Endpoints("127.0.0.1:8081");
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
            .setGroup(Resource.newBuilder().setName("stock"))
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
      MessageListenerWrapper listener =
          new MessageListenerWrapper(m -> ConsumeResult.SUCCESS, "stock");
      assertEquals(ConsumeResult.SUCCESS, listener.consume(view));
    }

    new PollingConditions(5)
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
          assertEquals(256, sent.getPayloadSize().getMinValue(), 3);
          assertEquals(256, received.getPayloadSize().getMinValue(), 3);
        });
  }

  private static Stream<StatsGroup> groups(String topic, String direction) {
    return dsmWriter.getGroups().stream()
        .filter(g ->
            g.getTags()
                .hasAllTags(
                    new String[] {"type:rocketmq", "topic:" + topic, "direction:" + direction}));
  }
}
