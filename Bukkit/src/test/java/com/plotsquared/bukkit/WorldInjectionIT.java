package com.plotsquared.bukkit;

import org.junit.jupiter.api.Test;

import java.lang.reflect.Constructor;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

class WorldInjectionIT {

    @Test
    void shadedGuiceAcceptsUnboundedWorld() throws Exception {
        URL jar = Path.of(System.getProperty("plugin.jar")).toUri().toURL();
        // The normal test classpath supplies unshaded Core and compile-time annotations.
        // Load the plugin from the actual distribution without either fallback.
        try (var plugin = new URLClassLoader(new URL[]{jar}, getClass().getClassLoader()) {
            @Override
            protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
                if (name.startsWith("javax.annotation.")) throw new ClassNotFoundException(name);
                if (!name.startsWith("com.plotsquared.")) return super.loadClass(name, resolve);
                synchronized (getClassLoadingLock(name)) {
                    Class<?> type = findLoadedClass(name);
                    if (type == null) type = findClass(name);
                    if (resolve) resolveClass(type);
                    return type;
                }
            }
        }) {
            var world = plugin.loadClass("com.plotsquared.core.generator.HybridPlotWorld");
            var injection = plugin.loadClass("com.plotsquared.google.spi.InjectionPoint");
            var point = injection.getMethod("forConstructor", Constructor.class)
                    .invoke(null, world.getConstructors()[0]);
            var dependencies = (List<?>) injection.getMethod("getDependencies").invoke(point);
            var nullable = plugin.loadClass("com.plotsquared.google.spi.Dependency").getMethod("isNullable");
            for (int i = 0; i < dependencies.size(); i++) {
                assertEquals(i == 1 || i == 3 || i == 4, nullable.invoke(dependencies.get(i)),
                        "Optional world parameters should be id, min and max. Parameter index " + i);
            }
        }
    }
}
