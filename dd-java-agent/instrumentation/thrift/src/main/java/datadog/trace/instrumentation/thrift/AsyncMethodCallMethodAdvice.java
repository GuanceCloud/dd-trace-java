package datadog.trace.instrumentation.thrift;

import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.activateSpan;
import static datadog.trace.bootstrap.instrumentation.api.Java8BytecodeBridge.currentContext;
import static datadog.trace.instrumentation.thrift.ThriftClientDecorator.CLIENT_DECORATOR;

import datadog.context.ContextHandle;
import datadog.context.ContextScope;
import datadog.trace.api.InstrumenterConfig;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.bootstrap.instrumentation.api.AgentTracer;
import net.bytebuddy.asm.Advice;
import org.apache.thrift.async.AsyncMethodCallback;
import org.apache.thrift.async.TAsyncMethodCall;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class AsyncMethodCallMethodAdvice {
  public static final Logger logger = LoggerFactory.getLogger(AsyncMethodCallMethodAdvice.class);

  @Advice.OnMethodEnter(suppress = Throwable.class)
  public static ContextHandle onEnter(
      @Advice.Local("methodScope") ContextScope scope,
      @Advice.This final TAsyncMethodCall methodCall,
      @Advice.AllArguments final Object[] args,
      @Advice.FieldValue("callback") final AsyncMethodCallback<Object> callback) {
    AgentSpan agentSpan = CLIENT_DECORATOR.createSpan(methodCall.getClass().getName(), null);
    scope = activateSpan(agentSpan);
    try {
      ThriftConstants.setValue(
          TAsyncMethodCall.class,
          methodCall,
          "callback",
          new DataDogAsyncMethodCallback<Object>(callback, agentSpan));
    } catch (Exception e) {
      if (logger.isDebugEnabled()) {
        logger.debug("set value callback fail", e);
      }
      logger.error("set value callback fail", e);
    }
    if (InstrumenterConfig.get().isLegacyContextManagerEnabled()) {
      AgentTracer.get().checkpointActiveForRollback();
      return null;
    }
    return currentContext().swap();
  }

  @Advice.OnMethodExit(onThrowable = Throwable.class, suppress = Throwable.class)
  public static void onExit(
      @Advice.Local("methodScope") ContextScope scope, @Advice.Enter ContextHandle checkpoint) {
    if (scope == null) {
      return;
    }
    try {
      if (InstrumenterConfig.get().isLegacyContextManagerEnabled()) {
        AgentTracer.get().rollbackActiveToCheckpoint();
      } else if (checkpoint != null) {
        checkpoint.swap();
      }
    } finally {
      scope.close();
    }
  }
}
