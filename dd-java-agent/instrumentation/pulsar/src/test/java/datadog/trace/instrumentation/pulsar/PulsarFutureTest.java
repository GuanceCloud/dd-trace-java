package datadog.trace.instrumentation.pulsar;

import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.activateSpan;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.startSpan;
import static datadog.trace.instrumentation.pulsar.UrlParser.parseUrl;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.context.Context;
import datadog.context.ContextScope;
import datadog.trace.agent.test.AbstractInstrumentationTest;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import java.lang.reflect.Proxy;
import java.util.Collections;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import org.apache.pulsar.client.api.Message;
import org.apache.pulsar.client.api.MessageId;
import org.apache.pulsar.client.api.Messages;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class PulsarFutureTest extends AbstractInstrumentationTest {
  private static final ConsumerData DATA = new ConsumerData("broker", "sub");

  @Test
  void brokerTagsOnlyContainHostAndPort() {
    String url = "pulsar+ssl://user:secret@localhost:6651/path?token=private#fragment";
    new ConsumerData(url, "sub").accept(message(null), null);
    assertEquals("localhost", writer.get(0).get(0).getTag("broker_url"));
    assertEquals(6651, writer.get(0).get(0).getTag("broker_port"));
    UrlData broker = ProducerData.create(url, "topic").url;
    assertEquals("localhost", broker.getHost());
    assertEquals(6651, broker.getPort());
  }

  @Test
  void omitsAmbiguousAddressesAndSupportsIpv6() {
    assertNull(parseUrl("pulsar://first:6650,user:secret@second:6650"));
    assertNull(parseUrl("pulsar://first;second"));
    assertNull(parseUrl("pulsar://user:secret@bad host"));
    assertNull(parseUrl("pulsar://host:99999"));
    assertNull(parseUrl(null));
    UrlData broker = parseUrl("pulsar://user@[::1]?token=private");
    assertEquals("[::1]", broker.getHost());
    assertNull(broker.getPort());
  }

  @Test
  void pendingReceiveDoesNotKeepCallerOpenOrChangeCapture() throws Exception {
    CompletableFuture<Message<?>> pending = new CompletableFuture<>();
    AgentSpan parent = startSpan("test", "parent");
    try (ContextScope ignored = activateSpan(parent)) {
      boolean capture = Context.isCaptureEnabled();
      DATA.observeAsync(pending, false);
      assertEquals(capture, Context.isCaptureEnabled());
      try {
        Context.setCaptureEnabled(false);
        DATA.observeAsync(new CompletableFuture<>(), false);
        assertFalse(Context.isCaptureEnabled());
      } finally {
        Context.setCaptureEnabled(capture);
      }
    } finally {
      parent.finish();
    }
    writer.waitForTraces(1);
    assertFalse(pending.isDone());
    pending.cancel(false);
  }

  @Test
  void observationPreservesCancellationAndFailure() {
    CompletableFuture<Message<?>> cancelled = new CompletableFuture<>();
    DATA.observeAsync(cancelled, false);
    assertTrue(cancelled.cancel(false));
    assertTrue(cancelled.isCancelled());

    CompletableFuture<Messages<?>> failed = new CompletableFuture<>();
    DATA.observeAsync(failed, false);
    Throwable error = new IllegalStateException("receive");
    failed.completeExceptionally(error);
    assertSame(error, assertThrows(CompletionException.class, failed::join).getCause());
    assertEquals(0, writer.size());
  }

  @ParameterizedTest
  @ValueSource(strings = {"getProperties", "getMessageId"})
  void metadataFailurePreservesDeliveryAndFinishesAnyStartedSpan(String failedMethod) {
    Message<?> message = message(failedMethod);
    CompletableFuture<Message<?>> source = new CompletableFuture<>();
    DATA.observeAsync(source, false);
    source.complete(message);
    assertSame(message, source.join());
    if (failedMethod.equals("getMessageId")) {
      assertEquals(1, writer.size());
    }
  }

  private static Message<?> message(String failedMethod) {
    return (Message<?>)
        Proxy.newProxyInstance(
            PulsarFutureTest.class.getClassLoader(),
            new Class<?>[] {Message.class},
            (p, m, a) -> {
              if (m.getName().equals(failedMethod))
                throw new IllegalStateException("metadata failed");
              switch (m.getName()) {
                case "getProperties":
                  return Collections.emptyMap();
                case "getTopicName":
                  return "topic";
                case "getMessageId":
                  return MessageId.latest;
                default:
                  return null;
              }
            });
  }
}
