package datadog.trace.instrumentation.rocketmq5;

import static datadog.trace.bootstrap.instrumentation.api.AgentPropagation.extractContextAndGetSpanContext;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.activateSpan;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.startSpan;
import static datadog.trace.instrumentation.rocketmq5.MessageViewGetter.GetterView;

import apache.rocketmq.v2.ReceiveMessageRequest;
import datadog.context.ContextScope;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.bootstrap.instrumentation.api.AgentSpanContext;
import java.util.List;
import org.apache.rocketmq.client.java.impl.consumer.ReceiveMessageResult;
import org.apache.rocketmq.client.java.message.MessageViewImpl;
import org.apache.rocketmq.shaded.com.google.common.util.concurrent.FutureCallback;

public class ReceiveSpanFinishingCallback implements FutureCallback<ReceiveMessageResult> {

  private final ReceiveMessageRequest request;
  private final Timer timer;
  private final boolean simpleConsumer;

  public ReceiveSpanFinishingCallback(
      ReceiveMessageRequest request, Timer timer, boolean simpleConsumer) {
    this.simpleConsumer = simpleConsumer;
    this.request = request;
    this.timer = timer;
  }

  @Override
  public void onSuccess(ReceiveMessageResult receiveMessageResult) {
    List<MessageViewImpl> messageViews = receiveMessageResult.getMessageViewImpls();
    // Don't create spans when no messages were received.
    if (messageViews.isEmpty()) {
      return;
    }
    String consumerGroup = request.getGroup().getName();
    String topic = request.getMessageQueue().getTopic().getName();

    for (MessageViewImpl messageView : messageViews) {
      AgentSpanContext parentContext = extractContextAndGetSpanContext(messageView, GetterView);
      AgentSpan childSpan;
      if (null != parentContext) {
        childSpan = startSpan("rocketmq", "receive_message", parentContext);
      } else {
        childSpan = startSpan("rocketmq", "receive_message");
      }
      childSpan.setServiceName("rocketmq-consume");
      childSpan.setTag("messageID", messageView.getMessageId());
      try (ContextScope ignored = activateSpan(childSpan)) {
        childSpan.setSpanType("rocketmq");
        childSpan.setTag("groupID", consumerGroup);
        childSpan.setTag("topic", topic);
        childSpan.setTag("status", "success");
        // Push consumers checkpoint at listener delivery, after local buffering.
        if (simpleConsumer) {
          RocketMqDataStreams.consume(childSpan, parentContext, messageView, consumerGroup);
        }
      } finally {
        childSpan.finish();
      }
    }
  }

  @Override
  public void onFailure(Throwable throwable) {}
}
