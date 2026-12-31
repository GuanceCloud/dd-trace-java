package test.pulsar;

import java.util.concurrent.CompletableFuture;
import org.apache.pulsar.client.api.MessageId;
import org.apache.pulsar.client.impl.MessageImpl;
import org.apache.pulsar.client.impl.SendCallback;

/** A callback in an application package so the actual sendComplete advice applies. */
public final class PulsarCallback implements SendCallback {
  private final CompletableFuture<MessageId> future = new CompletableFuture<>();
  private final Runnable action;

  public PulsarCallback() {
    this(null);
  }

  public PulsarCallback(Runnable action) {
    this.action = action;
  }

  @Override
  public void sendComplete(Exception error) {
    if (action != null) action.run();
    if (error != null) future.completeExceptionally(error);
    else future.complete(MessageId.latest);
  }

  @Override
  public void addCallback(MessageImpl<?> message, SendCallback callback) {}

  @Override
  public SendCallback getNextSendCallback() {
    return null;
  }

  @Override
  public MessageImpl<?> getNextMessage() {
    return null;
  }

  @Override
  public CompletableFuture<MessageId> getFuture() {
    return future;
  }
}
