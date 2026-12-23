package datadog.trace.agent.tooling.bytebuddy.matcher;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.lang.reflect.Constructor;
import net.bytebuddy.ByteBuddy;
import net.bytebuddy.dynamic.loading.ClassLoadingStrategy;
import org.tabletest.junit.TableTest;

class GroovyClassLoaderExclusionTest {
  @TableTest({
    "scenario              | loaderName                                               | excluded",
    "generated script      | groovy.lang.GroovyClassLoader$InnerLoader                | true    ",
    "generated call site   | org.codehaus.groovy.runtime.callsite.CallSiteClassLoader | true    ",
    "outer Groovy loader   | groovy.lang.GroovyClassLoader                            | false   ",
    "similar custom loader | groovy.lang.GroovyClassLoader$InnerLoaderSubclass        | false   ",
    "ordinary loader       | example.ApplicationClassLoader                           | false   "
  })
  void skipsOnlyKnownGeneratedLoaders(String loaderName, boolean excluded)
      throws ReflectiveOperationException {
    // Child-first loading keeps the fixtures independent of Groovy's own test-runtime classes.
    Class<? extends ClassLoader> loaderType =
        new ByteBuddy()
            .subclass(ClassLoader.class)
            .name(loaderName)
            .make()
            .load(getClass().getClassLoader(), ClassLoadingStrategy.Default.CHILD_FIRST)
            .getLoaded();
    Constructor<? extends ClassLoader> constructor =
        loaderType.getDeclaredConstructor(ClassLoader.class);
    constructor.setAccessible(true);
    ClassLoader loader = constructor.newInstance(getClass().getClassLoader());

    assertEquals(excluded, ClassLoaderMatchers.canSkipClassLoaderByName(loader));
  }
}
