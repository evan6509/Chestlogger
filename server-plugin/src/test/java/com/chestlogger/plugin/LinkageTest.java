package com.chestlogger.plugin;

import org.junit.jupiter.api.Test;

import java.lang.classfile.ClassFile;
import java.lang.classfile.constantpool.FieldRefEntry;
import java.lang.classfile.constantpool.MemberRefEntry;
import java.lang.invoke.MethodType;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.jar.JarFile;

import static org.junit.jupiter.api.Assertions.*;

// Also check references on paths that require a fully bootstrapped server,
// notably the item registry and JavaPlugin.onEnable.
class LinkageTest {
    @Test
    void packagedClassesLinkToThisApi() throws Exception {
        boolean spigot = System.getProperty("platform").startsWith("Spigot");
        Path file = Path.of(ChestLogger.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        ClassLoader loader = ChestLogger.class.getClassLoader();
        try (var jar = new JarFile(file.toFile())) {
            assertNotNull(jar.getEntry("LICENSE"));
            assertNotNull(jar.getEntry("com/chestlogger/plugin/PaperPlatform.class"));
            for (var entry : jar.stream().filter(e -> e.getName().endsWith(".class")).toList()) {
                assertTrue(entry.getName().startsWith("com/chestlogger/"), entry.getName());
                if (spigot && entry.getName().contains("/PaperPlatform")) continue;
                var model = ClassFile.of().parse(jar.getInputStream(entry).readAllBytes());
                assertEquals(69, model.majorVersion());
                for (var constant : model.constantPool()) {
                    if (!(constant instanceof MemberRefEntry ref)) continue;
                    String owner = ref.owner().asInternalName().replace('/', '.');
                    if (!owner.startsWith("org.bukkit.") && !owner.startsWith("io.papermc.")
                            && !owner.equals(ChestLogger.class.getName())) continue;
                    Class<?> type = Class.forName(owner, false, loader);
                    String name = ref.name().stringValue();
                    String descriptor = ref.type().stringValue();
                    if (ref instanceof FieldRefEntry) {
                        if (type == ChestLogger.class) continue;
                        assertEquals(descriptor, type.getField(name).getType().descriptorString());
                    } else if (name.equals("<init>")) {
                        type.getDeclaredConstructor(MethodType.fromMethodDescriptorString(descriptor, loader).parameterArray());
                    } else {
                        var expected = MethodType.fromMethodDescriptorString(descriptor, loader);
                        assertTrue(Arrays.stream(type.getMethods()).anyMatch(method -> method.getName().equals(name)
                            && MethodType.methodType(method.getReturnType(), method.getParameterTypes()).equals(expected)),
                            owner + "." + name + descriptor);
                    }
                }
            }
        }
    }
}
