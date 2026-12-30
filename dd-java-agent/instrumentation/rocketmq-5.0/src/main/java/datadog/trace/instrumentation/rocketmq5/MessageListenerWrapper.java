package datadog.trace.instrumentation.rocketmq5;

import static datadog.trace.bootstrap.instrumentation.api.AgentPropagation.extractContextAndGetSpanContext;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.activateSpan;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.startSpan;
import static datadog.trace.instrumentation.rocketmq5.MessageViewGetter.GetterView;

import datadog.context.ContextScope;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.bootstrap.instrumentation.api.AgentSpanContext;
import org.apache.rocketmq.client.apis.consumer.ConsumeResult;
import org.apache.rocketmq.client.apis.consumer.MessageListener;
import org.apache.rocketmq.client.apis.message.MessageView;

public class MessageListenerWrapper implements MessageListener {
  private final MessageListener delegator;
  private final String group;

  public MessageListenerWrapper(MessageListener delegator, String group) {
    this.group = group;
    this.delegator = delegator;
  }

  @Override
  public ConsumeResult consume(MessageView messageView) {
    AgentSpanContext parentContext = extractContextAndGetSpanContext(messageView, GetterView);

    AgentSpan span;
    if (null != parentContext) {
      span = startSpan("rocketmq", "messageListener", parentContext);
    } else {
      span = startSpan("rocketmq", "messageListener");
    }
    span.setSpanType("rocketmq");
    span.setTag("messageID", messageView.getMessageId());
    span.setServiceName("rocketmq-consume");
    span.setTag("topic", messageView.getTopic());
    span.setTag("tag", messageView.getTag());
    span.setTag("keys", messageView.getKeys());
    span.setTag("message_group", messageView.getMessageGroup());
    ContextScope scope = activateSpan(span);
    try {
      RocketMqDataStreams.consume(span, parentContext, messageView, group);
      return delegator.consume(messageView);
    } catch (Throwable throwable) {
      span.addThrowable(throwable);
      throw throwable;
    } finally {
      scope.close();
      span.finish();
    }
  }
}
