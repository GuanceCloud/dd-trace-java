package datadog.trace.instrumentation.rocketmq;

import static datadog.context.propagation.Propagators.defaultPropagator;
import static datadog.trace.api.DDTags.PATHWAY_HASH;
import static datadog.trace.api.datastreams.DataStreamsTags.Direction.INBOUND;
import static datadog.trace.bootstrap.instrumentation.api.AgentPropagation.DSM_CONCERN;
import static datadog.trace.bootstrap.instrumentation.api.AgentPropagation.extractContextAndGetSpanContext;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.activateSpan;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.startSpan;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.traceConfig;
import static datadog.trace.bootstrap.instrumentation.api.Java8BytecodeBridge.spanFromScope;
import static datadog.trace.instrumentation.rocketmq.TextMapExtractAdapter.GETTER;
import static datadog.trace.instrumentation.rocketmq.TextMapInjectAdapter.SETTER;

import datadog.context.Context;
import datadog.context.ContextScope;
import datadog.context.propagation.Propagator;
import datadog.context.propagation.Propagators;
import datadog.trace.api.Config;
import datadog.trace.api.datastreams.AgentDataStreamsMonitoring;
import datadog.trace.api.datastreams.DataStreamsContext;
import datadog.trace.api.datastreams.DataStreamsTags;
import datadog.trace.api.datastreams.PathwayContext;
import datadog.trace.api.naming.SpanNaming;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.bootstrap.instrumentation.api.AgentSpanContext;
import datadog.trace.bootstrap.instrumentation.api.AgentTracer;
import datadog.trace.bootstrap.instrumentation.api.InternalSpanTypes;
import datadog.trace.bootstrap.instrumentation.api.Tags;
import datadog.trace.bootstrap.instrumentation.api.UTF8BytesString;
import datadog.trace.bootstrap.instrumentation.decorator.ClientDecorator;
import java.lang.reflect.Method;
import java.net.SocketAddress;
import java.util.List;
import java.util.function.Supplier;
import org.apache.rocketmq.client.hook.ConsumeMessageContext;
import org.apache.rocketmq.client.hook.SendMessageContext;
import org.apache.rocketmq.client.producer.SendResult;
import org.apache.rocketmq.common.message.Message;
import org.apache.rocketmq.common.message.MessageExt;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class RocketMqDecorator extends ClientDecorator {
  private static final Logger log = LoggerFactory.getLogger(RocketMqDecorator.class);
  static final String ROCKETMQ = "rocketmq";
  public static final CharSequence ROCKETMQ_NAME = UTF8BytesString.create("rocketmq");
  private static final String BROKER_HOST = "bornHost";
  private static final String BROKER_ADDR = "bornAddr";
  private static final String BROKER_NAME = "brokerName";
  private static final String TOPIC = "topic";
  private static final String MESSAGING_ROCKETMQ_TAGS = "messaging.rocketmq.tags";
  private static final String MESSAGING_ROCKETMQ_BROKER_ADDRESS =
      "messaging.rocketmq.broker_address";
  private static final String MESSAGING_ROCKETMQ_SEND_RESULT = "messaging.rocketmq.send_result";
  private static final String MESSAGING_ROCKETMQ_QUEUE_ID = "messaging.rocketmq.queue_id";
  private static final String MESSAGING_ID = "messaging.id";
  private static final String MESSAGING_ROCKETMQ_QUEUE_OFFSET = "messaging.rocketmq.queue_offset";
  public boolean ignore = Config.get().getRocketMQConsumeIgnore();
  private final String spanKind;
  private final CharSequence spanType;
  private final Supplier<String> serviceNameSupplier;

  public static final RocketMqDecorator CONSUMER_DECORATE =
      new RocketMqDecorator(
          Tags.SPAN_KIND_CONSUMER,
          InternalSpanTypes.MESSAGE_CONSUMER,
          SpanNaming.instance().namingSchema().messaging().timeInQueueService(ROCKETMQ));

  public static final RocketMqDecorator PRODUCER_DECORATE =
      new RocketMqDecorator(
          Tags.SPAN_KIND_BROKER,
          InternalSpanTypes.MESSAGE_BROKER,
          SpanNaming.instance().namingSchema().messaging().timeInQueueService(ROCKETMQ));

  protected RocketMqDecorator(
      String spanKind, CharSequence spanType, Supplier<String> serviceNameSupplier) {
    this.spanKind = spanKind;
    this.spanType = spanType;
    this.serviceNameSupplier = serviceNameSupplier;
  }

  @Override
  protected String service() {
    return serviceNameSupplier.get();
  }

  @Override
  protected CharSequence component() {
    return ROCKETMQ_NAME;
  }

  @Override
  protected String spanKind() {
    return spanKind;
  }

  @Override
  protected String[] instrumentationNames() {
    return new String[] {"rocketmq", "rocketmq-client"};
  }

  @Override
  protected CharSequence spanType() {
    return ROCKETMQ_NAME;
  }

  private static final String LOCAL_SERVICE_NAME = "rocketmq";

  public ContextScope start(ConsumeMessageContext context) {
    MessageExt ext = context.getMsgList().get(0);

    AgentSpanContext parentContext = extractContextAndGetSpanContext(ext, GETTER);
    UTF8BytesString name = UTF8BytesString.create(ext.getTopic() + " receive");
    AgentSpan span;
    if (ignore) {
      span = startSpan("rocketmq", name);
      if (null != parentContext && null != parentContext.getTraceId()) {
        span.setTag("product_trace_id", parentContext.getTraceId().toString());
        span.setTag("product_span_id", parentContext.getSpanId());
      }
    } else {
      span = startSpan(name.toString(), name, parentContext);
    }

    span.setResourceName(name);
    String brokerName = "";
    try {
      Method method = ext.getClass().getMethod("getBrokerName");
      brokerName = (String) method.invoke(ext);
    } catch (Exception e) {
      // 方法不存在，可降级处理
      // System.err.println("getBrokerName 方法不存在");
    }

    if (!"".equals(brokerName)) {
      span.setTag(BROKER_NAME, brokerName);
    }

    String tags = ext.getTags();
    if (tags != null) {
      span.setTag(MESSAGING_ROCKETMQ_TAGS, tags);
    }
    span.setTag(TOPIC, ext.getTopic());
    span.setTag(MESSAGING_ROCKETMQ_QUEUE_ID, ext.getQueueId());
    span.setTag(MESSAGING_ROCKETMQ_QUEUE_OFFSET, ext.getQueueOffset());
    span.setTag(MESSAGING_ID, ext.getMsgId());
    SocketAddress storeHost = ext.getStoreHost();
    if (storeHost != null) {
      span.setTag(MESSAGING_ROCKETMQ_BROKER_ADDRESS, getBrokerHost(storeHost));
    }
    afterStart(span);
    if (traceConfig().isDataStreamsEnabled()) {
      checkpointBatch(context, span);
    }
    ContextScope scope = activateSpan(span);
    if (log.isDebugEnabled()) {
      log.debug("consumer span start topic:{}", ext.getTopic());
    }

    return scope;
  }

  private void checkpointBatch(ConsumeMessageContext context, AgentSpan span) {
    AgentDataStreamsMonitoring monitoring = AgentTracer.get().getDataStreamsMonitoring();
    List<MessageExt> messages = context.getMsgList();
    Propagator extractor = Propagators.forConcern(DSM_CONCERN);
    DataStreamsTags tags = null;
    String topic = null;
    // Only the first record owns the consumer span. Keep other records' pathways independent.
    for (int i = 0; i < messages.size(); i++) {
      try {
        MessageExt message = messages.get(i);
        if (topic == null || !topic.equals(message.getTopic())) {
          topic = message.getTopic();
          tags =
              DataStreamsTags.createBounded(ROCKETMQ, INBOUND, topic, context.getConsumerGroup());
        }
        DataStreamsContext dsm = inbound(message, tags);
        // Trace extraction may restart or ignore a trace. DSM follows the record's own header.
        AgentSpan parent =
            AgentSpan.fromContext(extractor.extract(Context.root(), message, GETTER));
        PathwayContext pathway = parent == null ? null : parent.spanContext().getPathwayContext();
        if (pathway == null) {
          pathway = monitoring.newPathwayContext();
        }
        if (i == 0) {
          PathwayContext current = span.spanContext().getPathwayContext();
          if (current != null && !current.isStarted()) {
            span.spanContext().mergePathwayContext(pathway);
          }
          if (current != null
              && span.spanContext().getPathwayContext().getHash() == pathway.getHash()) {
            monitoring.setCheckpoint(span, dsm);
            continue;
          }
        }
        pathway.setCheckpoint(dsm, monitoring::add);
        if (i == 0) {
          span.setTag(PATHWAY_HASH, Long.toUnsignedString(pathway.getHash()));
        }
      } catch (Throwable failure) {
        log.debug("Unable to checkpoint RocketMQ delivery", failure);
      }
    }
  }

  private static DataStreamsContext inbound(MessageExt message, DataStreamsTags tags) {
    long born = message.getBornTimestamp();
    return DataStreamsContext.create(
        tags,
        born > 0 && born <= System.currentTimeMillis() ? born : 0,
        RocketMqSendState.bodySize(message));
  }

  private static String getBrokerHost(SocketAddress storeHost) {
    return storeHost.toString().replace("/", "");
  }

  public void end(ConsumeMessageContext context, ContextScope scope) {
    if (context == null || context.getMsgList() == null || context.getMsgList().isEmpty()) {
      return;
    }

    if (null == spanFromScope(scope)) {
      return;
    }

    String status = context.getStatus();

    AgentSpan span = spanFromScope(scope);
    span.setTag("status", status);
    beforeFinish(span);
    if (log.isDebugEnabled()) {
      log.debug("consumer span end");
    }
  }

  public AgentSpan start(SendMessageContext context) {
    String topic = context.getMessage().getTopic();
    UTF8BytesString spanName = UTF8BytesString.create(topic + " send");
    AgentSpan span = startSpan(ROCKETMQ, spanName);
    span.setResourceName(spanName);

    span.setTag(BROKER_HOST, context.getBornHost());
    span.setTag(BROKER_ADDR, context.getBrokerAddr());
    if (context.getMessage() != null) {
      String tags = context.getMessage().getTags();
      if (tags != null) {
        span.setTag(MESSAGING_ROCKETMQ_TAGS, tags);
      }
    }

    Message message = context.getMessage();
    if (null != message) {
      span.setTag(TOPIC, message.getTopic());
    }
    SendResult sendResult = context.getSendResult();
    if (null != sendResult) {
      span.setTag(MESSAGING_ID, sendResult.getMsgId());
    }
    String brokerAddr = context.getBrokerAddr();
    if (brokerAddr != null) {
      span.setTag(MESSAGING_ROCKETMQ_BROKER_ADDRESS, brokerAddr);
    }
    afterStart(span);
    defaultPropagator().inject(span, context, SETTER);
    try {
      DataStreamsContext dsm = RocketMqSendState.checkpoint(message);
      if (dsm != null) {
        PathwayContext pathway = span.spanContext().getPathwayContext();
        AgentDataStreamsMonitoring monitoring = AgentTracer.get().getDataStreamsMonitoring();
        String encoded;
        synchronized (pathway) {
          monitoring.setCheckpoint(span, dsm);
          encoded = pathway.encode();
        }
        if (encoded != null) {
          RocketMqSendState.inject(message, encoded);
        }
      }
    } catch (Throwable failure) {
      log.debug("Unable to checkpoint RocketMQ send", failure);
    }
    // Send hooks can complete on a different thread. Keep only the span, never a thread scope.

    if (log.isDebugEnabled()) {
      log.debug("send span start topic:{}", topic);
    }
    return span;
  }

  public void end(SendMessageContext context, AgentSpan span) {
    if (context == null) {
      return;
    }
    Exception exception = context.getException();
    if (span == null) {
      return;
    }
    if (null != exception) {
      onError(span, exception);
    }
    if (context.getSendResult() != null && context.getSendResult().getSendStatus() != null) {
      span.setTag(MESSAGING_ROCKETMQ_SEND_RESULT, context.getSendResult().getSendStatus().name());
    }

    beforeFinish(span);
    if (log.isDebugEnabled()) {
      log.debug("send span end");
    }
  }
}
