/*
 * Copyright The OpenTelemetry Authors
 * SPDX-License-Identifier: Apache-2.0
 */

package datadog.trace.instrumentation.logback;

import static datadog.trace.agent.tooling.bytebuddy.matcher.NameMatchers.named;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.activeSpan;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.traceConfig;
import static java.util.Collections.singletonMap;
import static net.bytebuddy.matcher.ElementMatchers.isBootstrapClassLoader;
import static net.bytebuddy.matcher.ElementMatchers.isMethod;
import static net.bytebuddy.matcher.ElementMatchers.isPublic;
import static net.bytebuddy.matcher.ElementMatchers.not;
import static net.bytebuddy.matcher.ElementMatchers.takesArgument;
import static net.bytebuddy.matcher.ElementMatchers.takesArguments;

import ch.qos.logback.classic.spi.ILoggingEvent;
import com.google.auto.service.AutoService;
import datadog.trace.agent.tooling.Instrumenter;
import datadog.trace.agent.tooling.InstrumenterModule;
import datadog.trace.api.InstrumenterConfig;
import datadog.trace.bootstrap.InstrumentationContext;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.bootstrap.instrumentation.api.AgentSpanContext;
import java.util.Map;
import net.bytebuddy.asm.Advice;
import net.bytebuddy.description.method.MethodDescription;
import net.bytebuddy.matcher.ElementMatcher;

@AutoService(InstrumenterModule.class)
public class LogbackLoggerInstrumentation extends InstrumenterModule.ContextTracking
    implements Instrumenter.ForSingleType, Instrumenter.HasMethodAdvice {

  public LogbackLoggerInstrumentation() {
    super("logback", "logs-intake", "logs-intake-logback");
  }

  @Override
  public ElementMatcher.Junction<ClassLoader> classLoaderMatcher() {
    // MDC capture works on bootstrap Logback. Only log submission needs an injected helper.
    return submitsLogs() ? not(isBootstrapClassLoader()) : super.classLoaderMatcher();
  }

  @Override
  public String instrumentedType() {
    return "ch.qos.logback.classic.Logger";
  }

  @Override
  public Map<String, String> contextStore() {
    return singletonMap(
        "ch.qos.logback.classic.spi.ILoggingEvent", AgentSpanContext.class.getName());
  }

  private static boolean submitsLogs() {
    InstrumenterConfig config = InstrumenterConfig.get();
    return config.isAppLogsCollectionEnabled()
        || (config.isTraceEnabled() && config.isAgentlessLogSubmissionEnabled());
  }

  @Override
  public String[] helperClassNames() {
    return submitsLogs() ? new String[] {packageName + ".LogsIntakeHelper"} : new String[0];
  }

  @Override
  public void methodAdvice(MethodTransformer transformer) {
    ElementMatcher.Junction<MethodDescription> callAppenders =
        isMethod()
            .and(isPublic())
            .and(named("callAppenders"))
            .and(takesArguments(1))
            .and(takesArgument(0, named("ch.qos.logback.classic.spi.ILoggingEvent")));
    transformer.applyAdvice(
        callAppenders, LogbackLoggerInstrumentation.class.getName() + "$CallAppendersAdvice");
    if (submitsLogs()) {
      transformer.applyAdvice(
          callAppenders, LogbackLoggerInstrumentation.class.getName() + "$LogsIntakeAdvice");
    }
  }

  public static class CallAppendersAdvice {
    @Advice.OnMethodEnter(suppress = Throwable.class)
    public static void onEnter(@Advice.Argument(0) ILoggingEvent event) {
      if (event == null) {
        return;
      }
      AgentSpan span = activeSpan();

      if (span != null && traceConfig(span).isLogsInjectionEnabled()) {
        InstrumentationContext.get(ILoggingEvent.class, AgentSpanContext.class)
            .put(event, span.spanContext());
      }
    }
  }

  public static class LogsIntakeAdvice {
    @Advice.OnMethodEnter(suppress = Throwable.class)
    public static void onEnter(@Advice.Argument(0) ILoggingEvent event) {
      if (event != null) {
        LogsIntakeHelper.log(event);
      }
    }
  }
}
