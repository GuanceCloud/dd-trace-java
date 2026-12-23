package datadog.trace.instrumentation.thrift;

import static datadog.trace.agent.tooling.bytebuddy.matcher.HierarchyMatchers.implementsInterface;
import static datadog.trace.agent.tooling.bytebuddy.matcher.NameMatchers.named;
import static datadog.trace.agent.tooling.bytebuddy.matcher.NameMatchers.namedOneOf;
import static datadog.trace.instrumentation.thrift.ThriftConstants.INSTRUMENTATION_NAME;
import static datadog.trace.instrumentation.thrift.ThriftConstants.INSTRUMENTATION_NAME_SERVER;
import static datadog.trace.instrumentation.thrift.ThriftConstants.T_ASYNC_PROCESSOR;
import static datadog.trace.instrumentation.thrift.ThriftConstants.T_BASE_ASYNC_PROCESSOR;
import static datadog.trace.instrumentation.thrift.ThriftConstants.T_BASE_PROCESSOR;
import static datadog.trace.instrumentation.thrift.ThriftConstants.T_MULTIPLEXED_PROCESSOR;
import static datadog.trace.instrumentation.thrift.ThriftConstants.T_PROCESSOR;
import static net.bytebuddy.matcher.ElementMatchers.isMethod;
import static net.bytebuddy.matcher.ElementMatchers.isPublic;
import static net.bytebuddy.matcher.ElementMatchers.not;

import com.google.auto.service.AutoService;
import datadog.trace.agent.tooling.Instrumenter;
import datadog.trace.agent.tooling.InstrumenterModule;
import net.bytebuddy.description.type.TypeDescription;
import net.bytebuddy.matcher.ElementMatcher;

/**
 * @Description @Author lenovo @Date 2022/11/24 9:34
 */
@AutoService(InstrumenterModule.class)
public class TProcessorInstrumentation extends InstrumenterModule.Tracing
    implements Instrumenter.ForTypeHierarchy, Instrumenter.HasMethodAdvice {

  public TProcessorInstrumentation() {
    super(INSTRUMENTATION_NAME, INSTRUMENTATION_NAME_SERVER);
  }

  @Override
  public String hierarchyMarkerType() {
    return T_PROCESSOR;
  }

  @Override
  public ElementMatcher<TypeDescription> hierarchyMatcher() {
    return implementsInterface(namedOneOf(hierarchyMarkerType(), T_ASYNC_PROCESSOR))
        .and(not(named(T_BASE_ASYNC_PROCESSOR)))
        .and(not(named(T_BASE_PROCESSOR)))
        .and(not(named(T_MULTIPLEXED_PROCESSOR)));
  }

  @Override
  public void methodAdvice(MethodTransformer transformation) {
    transformation.applyAdvice(
        isMethod().and(isPublic()).and(named("process")), packageName + ".TProcessorProcessAdvice");
  }

  @Override
  public String[] helperClassNames() {
    return new String[] {
      packageName + ".ThriftConstants",
      packageName + ".ThriftBaseDecorator",
      packageName + ".ThriftConstants$Tags",
      packageName + ".AbstractContext",
      packageName + ".ServerInProtocolWrapper",
      packageName + ".ExtractAdepter",
      packageName + ".CTProtocolFactory",
      packageName + ".STProtocolFactory",
      packageName + ".ThriftServerDecorator",
      packageName + ".TProcessorProcessAdvice",
      packageName + ".Context"
    };
  }
}
