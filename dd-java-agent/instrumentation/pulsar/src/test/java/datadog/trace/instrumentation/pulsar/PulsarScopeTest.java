package datadog.trace.instrumentation.pulsar;

import static datadog.trace.agent.test.utils.TestContextStores.testContextStore;
import static datadog.trace.api.datastreams.PathwayContext.PROPAGATION_KEY_BASE64;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.activateSpan;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.activeSpan;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.startSpan;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

import datadog.context.ContextScope;
import datadog.trace.agent.test.AbstractInstrumentationTest;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import java.lang.reflect.Proxy;
import java.nio.ByteBuffer;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicReference;
import org.apache.pulsar.client.api.Message;
import org.apache.pulsar.client.api.MessageId;
import org.apache.pulsar.client.api.Schema;
import org.apache.pulsar.client.impl.MessageImpl;
import org.apache.pulsar.client.impl.SendCallback;
import org.apache.pulsar.common.api.proto.MessageMetadata;
import org.junit.jupiter.api.Test;
import test.pulsar.PulsarCallback;

class PulsarScopeTest extends AbstractInstrumentationTest {
  @Test
  void disabledDsmDoesNotAddPathwayProperties() {
    MessageImpl<byte[]> message =
        MessageImpl.create(new MessageMetadata(), ByteBuffer.allocate(16), Schema.BYTES, "orders");
    ContextScope scope =
        ProducerDecorator.start(
            PulsarRequest.create(
                message, ProducerData.create("pulsar://localhost:6650", "orders")));
    AgentSpan send = AgentSpan.fromScope(scope);
    scope.close();
    send.finish();
    assertFalse(
        message.getMessageBuilder().getPropertiesList().stream()
            .anyMatch(p -> PROPAGATION_KEY_BASE64.equals(p.getKey())));
  }

  @Test
  void listenerPreservesBusinessExceptionAndParent() {
    IllegalStateException failure = new IllegalStateException("business failed");
    MessageListenerWrapper<String> listener =
        new MessageListenerWrapper<>((c, m) -> {
          throw failure;
        });
    AgentSpan parent = startSpan("test", "parent");
    try (ContextScope ignored = activateSpan(parent)) {
      assertSame(
          failure,
          assertThrows(IllegalStateException.class, () -> listener.received(null, message())));
      assertSame(parent, activeSpan());
    } finally {
      parent.finish();
    }
  }

  @Test
  void listenerSuccessRestoresParent() {
    Message<String> message = message();
    MessageListenerWrapper<String> listener =
        new MessageListenerWrapper<>((c, m) -> {
          assertSame(message, m);
          assertNotNull(activeSpan());
        });
    AgentSpan parent = startSpan("test", "parent");
    try (ContextScope ignored = activateSpan(parent)) {
      listener.received(null, message);
      assertSame(parent, activeSpan());
    } finally {
      parent.finish();
    }
  }

  @Test
  void realProducerSynchronousRejectionRestoresParent() throws Exception {
    org.apache.pulsar.client.impl.ProducerImpl<?> producer =
        new org.objenesis.ObjenesisStd()
            .newInstance(org.apache.pulsar.client.impl.ProducerImpl.class);
    testContextStore(org.apache.pulsar.client.impl.ProducerImpl.class, ProducerData.class)
        .put(producer, ProducerData.create("pulsar://localhost:6650", "topic"));
    AgentSpan parent = startSpan("test", "parent");
    try (ContextScope ignored = activateSpan(parent)) {
      assertThrows(
          IllegalArgumentException.class,
          () -> producer.sendAsync(message(), new PulsarCallback()));
      assertSame(parent, activeSpan());
    } finally {
      testContextStore(org.apache.pulsar.client.impl.ProducerImpl.class, ProducerData.class)
          .remove(producer);
      parent.finish();
    }
    writer.waitForTraces(1);
    assertEquals(2, writer.get(0).size());
  }

  @Test
  void asyncAndInlineCallbacksRestoreParentAndFinishOnce() throws Exception {
    for (boolean inline : new boolean[] {false, true}) {
      AgentSpan parent = startSpan("test", "parent");
      AgentSpan send;
      final java.util.concurrent.atomic.AtomicInteger calls =
          new java.util.concurrent.atomic.AtomicInteger();
      try (ContextScope ignored = activateSpan(parent)) {
        send = startSpan("pulsar", "topic send");
        PulsarCallback callback =
            new PulsarCallback(
                new Runnable() {
                  @Override
                  public void run() {
                    assertSame(send, activeSpan());
                    calls.incrementAndGet();
                  }
                });
        SendCompletion completion = new SendCompletion(send);
        testContextStore(SendCallback.class, SendCompletion.class).put(callback, completion);
        try (ContextScope sendScope = activateSpan(send)) {
          if (inline) callback.sendComplete(null);
        }
        completion.onSendExit(callback, null, null);
        assertSame(parent, activeSpan());
        if (!inline) {
          java.util.concurrent.atomic.AtomicReference<Throwable> failure =
              new java.util.concurrent.atomic.AtomicReference<>();
          Thread worker =
              new Thread(() -> {
                try {
                  AgentSpan before = activeSpan();
                  callback.sendComplete(null);
                  assertSame(before, activeSpan());
                } catch (Throwable t) {
                  failure.set(t);
                }
              });
          worker.start();
          worker.join(5000);
          assertFalse(worker.isAlive());
          assertNull(failure.get());
        }
        assertEquals(1, calls.get());
        testContextStore(SendCallback.class, SendCompletion.class).remove(callback);
      } finally {
        parent.finish();
      }
    }
    writer.waitForTraces(2);
    assertEquals(2, writer.get(0).size());
    assertEquals(2, writer.get(1).size());
  }

  @Test
  void callbackExceptionAndSendRejectionFinishAndRestoreParent() throws Exception {
    AgentSpan parent = startSpan("test", "parent");
    RuntimeException failure = new IllegalStateException("callback failed");
    try (ContextScope ignored = activateSpan(parent)) {
      AgentSpan send = startSpan("pulsar", "topic send");
      PulsarCallback callback =
          new PulsarCallback(
              new Runnable() {
                @Override
                public void run() {
                  throw failure;
                }
              });
      SendCompletion completion = new SendCompletion(send);
      testContextStore(SendCallback.class, SendCompletion.class).put(callback, completion);
      completion.onSendExit(callback, null, null);
      assertSame(
          failure, assertThrows(IllegalStateException.class, () -> callback.sendComplete(null)));
      assertSame(parent, activeSpan());
      assertFalse(callback.getFuture().isDone());
      testContextStore(SendCallback.class, SendCompletion.class).remove(callback);
      AgentSpan rejected = startSpan("pulsar", "rejected send");
      new SendCompletion(rejected).onSendExit(new PulsarCallback(), failure, null);
      assertSame(parent, activeSpan());
    } finally {
      parent.finish();
    }
    writer.waitForTraces(1);
    assertEquals(3, writer.get(0).size());
  }

  @Test
  void batchFollowerFinishesOnItsOwnFutureWithoutSendComplete() throws Exception {
    PulsarCallback callback = new PulsarCallback();
    AgentSpan send = startSpan("pulsar", "batch send");
    new SendCompletion(send).onSendExit(callback, null, null);
    assertEquals(0, writer.size());
    callback.getFuture().completeExceptionally(new IllegalStateException("send failed"));
    writer.waitForTraces(1);
    assertEquals(1, writer.get(0).size());
    assertEquals(1, writer.get(0).get(0).getError());
  }

  @Test
  void reusedCallbackWithoutFutureEndsOnlyItsOwnSendAndReportsLateErrors() throws Exception {
    SendCallback callback =
        (SendCallback)
            Proxy.newProxyInstance(
                getClass().getClassLoader(),
                new Class<?>[] {SendCallback.class},
                (proxy, method, args) -> {
                  if ("getFuture".equals(method.getName())) {
                    throw new UnsupportedOperationException();
                  }
                  return null;
                });
    SendCompletion first = new SendCompletion(startSpan("pulsar", "first"));
    SendCompletion second = new SendCompletion(startSpan("pulsar", "second"));
    SendCallback one =
        first.bind(callback, testContextStore(SendCallback.class, SendCompletion.class));
    SendCallback two =
        second.bind(callback, testContextStore(SendCallback.class, SendCompletion.class));
    first.onSendExit(callback, null, null);
    second.onSendExit(callback, null, null);
    assertEquals(0, writer.size());
    two.sendComplete(new IllegalStateException("failed"));
    assertEquals(1, writer.size());
    assertEquals("second", writer.get(0).get(0).getOperationName().toString());
    assertEquals(1, writer.get(0).get(0).getError());
    one.sendComplete(null);
    assertEquals(2, writer.size());
    assertEquals(0, writer.get(1).get(0).getError());
  }

  @Test
  void reusedCallbackTracksDistinctBatchFuturesAndNonconsecutiveSharing() {
    CompletableFuture<MessageId> shared = new CompletableFuture<>();
    AtomicReference<CompletableFuture<MessageId>> current = new AtomicReference<>(shared);
    SendCallback callback =
        (SendCallback)
            Proxy.newProxyInstance(
                getClass().getClassLoader(),
                new Class<?>[] {SendCallback.class},
                (proxy, method, args) ->
                    "getFuture".equals(method.getName()) ? current.get() : null);
    SendCallback first = sendWith(callback, "first");
    CompletableFuture<MessageId> unique = new CompletableFuture<>();
    current.set(unique);
    sendWith(callback, "unique");
    current.set(shared);
    SendCallback third = sendWith(callback, "third");
    shared.complete(MessageId.latest);
    assertEquals(0, writer.size());
    unique.complete(MessageId.latest);
    assertEquals(1, writer.size());
    assertEquals("unique", writer.get(0).get(0).getOperationName().toString());
    third.sendComplete(null);
    first.sendComplete(new IllegalStateException("failed"));
    assertEquals(3, writer.size());
    assertEquals(1, writer.get(2).get(0).getError());

    CompletableFuture<MessageId> next = new CompletableFuture<>();
    current.set(next);
    sendWith(callback, "next");
    next.completeExceptionally(new IllegalStateException("late failure"));
    assertEquals(4, writer.size());
    assertEquals(1, writer.get(3).get(0).getError());
  }

  private static SendCallback sendWith(SendCallback callback, String operation) {
    SendCompletion completion = new SendCompletion(startSpan("pulsar", operation));
    SendCallback bound =
        completion.bind(callback, testContextStore(SendCallback.class, SendCompletion.class));
    completion.onSendExit(bound, null, null);
    return bound;
  }

  @Test
  void sharedFutureCannotCompleteAnotherInvocation() {
    PulsarCallback callback = new PulsarCallback();
    SendCompletion first = new SendCompletion(startSpan("pulsar", "first"));
    SendCompletion second = new SendCompletion(startSpan("pulsar", "second"));
    SendCallback one =
        first.bind(callback, testContextStore(SendCallback.class, SendCompletion.class));
    first.onSendExit(callback, null, null);
    SendCallback two =
        second.bind(callback, testContextStore(SendCallback.class, SendCompletion.class));
    two.sendComplete(null);
    assertEquals(0, writer.size());
    second.onSendExit(callback, null, null);
    assertEquals(1, writer.size());
    assertEquals("second", writer.get(0).get(0).getOperationName().toString());
    one.sendComplete(new IllegalStateException("failed"));
    assertEquals(2, writer.size());
    assertEquals(1, writer.get(1).get(0).getError());
  }

  @Test
  void telemetryFailureCannotReplaceCallbackException() {
    RuntimeException business =
        new IllegalStateException("callback") {
          @Override
          public Throwable getCause() {
            throw new IllegalStateException("cannot inspect exception");
          }
        };
    PulsarCallback callback =
        new PulsarCallback(() -> {
          throw business;
        });
    SendCompletion completion = new SendCompletion(startSpan("pulsar", "callback"));
    SendCallback bound =
        completion.bind(callback, testContextStore(SendCallback.class, SendCompletion.class));
    completion.onSendExit(bound, null, null);
    assertSame(business, assertThrows(IllegalStateException.class, () -> bound.sendComplete(null)));
    assertNull(activeSpan());
    assertEquals(1, writer.size());
  }

  @Test
  void inlineFutureSuccessDoesNotHideCallbackFailureOrFinishInsideScope() {
    AgentSpan send = startSpan("pulsar", "send");
    SendCompletion completion = new SendCompletion(send);
    RuntimeException error = new IllegalStateException("callback failed after completion");
    PulsarCallback callback =
        new PulsarCallback(
            new Runnable() {
              @Override
              public void run() {
                completion.accept(MessageId.latest, null);
                assertSame(send, activeSpan());
                assertEquals(0, writer.size());
                throw error;
              }
            });
    SendCallback bound =
        completion.bind(callback, testContextStore(SendCallback.class, SendCompletion.class));
    completion.onSendExit(callback, null, activateSpan(send));
    assertSame(error, assertThrows(IllegalStateException.class, () -> bound.sendComplete(null)));
    assertNull(activeSpan());
    assertEquals(1, writer.size());
    assertEquals(1, writer.get(0).get(0).getError());
  }

  @SuppressWarnings("unchecked")
  static Message<String> message() {
    Map<String, String> headers = new HashMap<>();
    headers.put("x-datadog-trace-id", "123");
    headers.put("x-datadog-parent-id", "456");
    return (Message<String>)
        Proxy.newProxyInstance(
            PulsarScopeTest.class.getClassLoader(),
            new Class<?>[] {Message.class},
            (o, m, a) -> {
              switch (m.getName()) {
                case "getProperties":
                  return headers;
                case "getTopicName":
                  return "topic";
                case "size":
                  return 1;
                case "getData":
                  return new byte[] {1};
                case "getMessageId":
                  return MessageId.latest;
                default:
                  return null;
              }
            });
  }
}
