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
import java.util.concurrent.TimeoutException;
import org.apache.pulsar.client.api.Message;
import org.apache.pulsar.client.api.MessageId;
import org.apache.pulsar.client.api.Messages;
import org.junit.jupiter.api.Test;

class PulsarFutureTest extends AbstractInstrumentationTest {
  private static final ConsumerData DATA = new ConsumerData("broker", "sub");

  @Test
  void brokerTagsOnlyContainHostAndPort() {
    String url = "pulsar+ssl://user:secret@localhost:6651/path?token=private#fragment";
    new ConsumerData(url, "sub").observe(message(false));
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
      DATA.observe(pending);
      assertEquals(capture, Context.isCaptureEnabled());
      try {
        Context.setCaptureEnabled(false);
        DATA.observe(new CompletableFuture<>());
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
  void pooledReceivePreservesCancellationFailureAndTimeout() {
    CompletableFuture<Message<?>> single = new CompletableFuture<>();
    assertTrue(DATA.observeAsync(single, true).cancel(false));
    assertTrue(single.isCancelled());

    CompletableFuture<Messages<?>> batch = new CompletableFuture<>();
    CompletableFuture<Messages<?>> delivery = DATA.observeAsync(batch, true);
    batch.cancel(false);
    assertTrue(delivery.isCancelled());

    CompletableFuture<Message<?>> failed = new CompletableFuture<>();
    CompletableFuture<Message<?>> result = DATA.observeAsync(failed, true);
    RuntimeException failure = new IllegalStateException("receive failed");
    failed.completeExceptionally(failure);
    assertSame(failure, assertThrows(CompletionException.class, result::join).getCause());

    CompletableFuture<Message<?>> pending = new CompletableFuture<>();
    TimeoutException timeout = new TimeoutException();
    assertTrue(DATA.observeAsync(pending, true).completeExceptionally(timeout));
    assertSame(timeout, assertThrows(CompletionException.class, pending::join).getCause());
    assertFalse(pending.complete(message(false)));
    assertTrue(writer.isEmpty());
  }

  @Test
  void forcedCompletionCannotLeaveAPooledReceivePending() {
    CompletableFuture<Message<?>> source = new CompletableFuture<>();
    CompletableFuture<Message<?>> delivery = DATA.observeAsync(source, true);
    TimeoutException error = new TimeoutException();
    delivery.obtrudeException(error);
    assertSame(error, assertThrows(CompletionException.class, source::join).getCause());
    assertFalse(source.complete(message(false)));

    CompletableFuture<Message<?>> next = new CompletableFuture<>();
    DATA.observeAsync(next, true).obtrudeValue(null);
    assertFalse(next.complete(message(false)));
    assertNull(next.join());

    CompletableFuture<Message<?>> last = new CompletableFuture<>();
    PooledReceive<?> pending = (PooledReceive<?>) DATA.observeAsync(last, true);
    assertSame(pending, pending.completeAsync(() -> null, Runnable::run));
    assertFalse(last.complete(message(false)));
    assertNull(pending.join());
    assertTrue(writer.isEmpty());
  }

  @Test
  void singleFailurePreservesTheOriginalException() {
    CompletableFuture<Message<?>> source = new CompletableFuture<>();
    CompletableFuture<Message<?>> result = DATA.observe(source);
    RuntimeException failure = new IllegalStateException("receive failed");
    source.completeExceptionally(failure);
    assertTrue(result.isDone());
    assertSame(failure, assertThrows(CompletionException.class, result::join).getCause());
  }

  @Test
  void batchFailurePreservesTheOriginalException() {
    CompletableFuture<Messages<?>> source = new CompletableFuture<>();
    CompletableFuture<Messages<?>> result = DATA.observe(source);
    RuntimeException failure = new IllegalStateException("batch failed");
    source.completeExceptionally(failure);
    assertTrue(result.isDone());
    assertSame(failure, assertThrows(CompletionException.class, result::join).getCause());
  }

  @Test
  void singleCancellationIsPreservedInBothDirections() {
    CompletableFuture<Message<?>> source = new CompletableFuture<>();
    CompletableFuture<Message<?>> result = DATA.observe(source);
    source.cancel(false);
    assertTrue(result.isCancelled());
    source = new CompletableFuture<>();
    result = DATA.observe(source);
    result.cancel(false);
    assertTrue(source.isCancelled());
  }

  @Test
  void batchCancellationIsPreservedInBothDirections() {
    CompletableFuture<Messages<?>> source = new CompletableFuture<>();
    CompletableFuture<Messages<?>> result = DATA.observe(source);
    source.cancel(false);
    assertTrue(result.isCancelled());
    source = new CompletableFuture<>();
    result = DATA.observe(source);
    result.cancel(false);
    assertTrue(source.isCancelled());
  }

  @Test
  void nullResultsCompleteNormally() {
    CompletableFuture<Message<?>> result = DATA.observe(CompletableFuture.completedFuture(null));
    assertTrue(result.isDone());
    assertNull(result.join());
    CompletableFuture<Messages<?>> batch = DATA.observe(CompletableFuture.completedFuture(null));
    assertTrue(batch.isDone());
    assertNull(batch.join());
  }

  @Test
  void tracingFailureCannotPreventMessageDelivery() {
    Message<?> message = message(true);
    CompletableFuture<Message<?>> source = new CompletableFuture<>();
    CompletableFuture<Message<?>> result = DATA.observe(source);
    source.complete(message);
    assertTrue(result.isDone());
    assertSame(message, result.join());
  }

  @Test
  void successfulReceiveKeepsTheOriginalMessage() {
    Message<?> message = message(false);
    CompletableFuture<Message<?>> source = new CompletableFuture<>();
    CompletableFuture<Message<?>> result = DATA.observe(source);
    assertFalse(result.isDone());
    source.complete(message);
    assertSame(message, result.join());
  }

  @Test
  void successfulBatchKeepsTheMessagesAndTracesEachOne() throws Exception {
    java.util.List<Message<?>> messages = java.util.Arrays.asList(message(false), message(false));
    Messages<?> batch =
        (Messages<?>)
            Proxy.newProxyInstance(
                PulsarFutureTest.class.getClassLoader(),
                new Class<?>[] {Messages.class},
                (p, m, a) -> {
                  switch (m.getName()) {
                    case "iterator":
                      return messages.iterator();
                    case "size":
                      return messages.size();
                    default:
                      return null;
                  }
                });
    CompletableFuture<Messages<?>> source = new CompletableFuture<>();
    CompletableFuture<Messages<?>> result = DATA.observe(source);
    source.complete(batch);
    assertSame(batch, result.join());
    writer.waitForTraces(2);
  }

  @Test
  void absentFutureDoesNotMaskAnSdkException() {
    assertNull(DATA.observe(null));
  }

  @Test
  void lateMetadataFailureStillFinishesTheReceiveSpan() {
    Message<?> message =
        (Message<?>)
            Proxy.newProxyInstance(
                PulsarFutureTest.class.getClassLoader(),
                new Class<?>[] {Message.class},
                (p, m, a) -> {
                  switch (m.getName()) {
                    case "getProperties":
                      return Collections.emptyMap();
                    case "getTopicName":
                      return "topic";
                    case "getMessageId":
                      throw new IllegalStateException("late metadata failed");
                    default:
                      return null;
                  }
                });
    CompletableFuture<Message<?>> result = DATA.observe(CompletableFuture.completedFuture(message));
    assertSame(message, result.join());
    assertEquals(1, writer.size());
  }

  static Message<?> message(boolean failMetadata) {
    return (Message<?>)
        Proxy.newProxyInstance(
            PulsarFutureTest.class.getClassLoader(),
            new Class<?>[] {Message.class},
            (p, m, a) -> {
              switch (m.getName()) {
                case "getProperties":
                  if (failMetadata) throw new IllegalStateException("metadata failed");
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
