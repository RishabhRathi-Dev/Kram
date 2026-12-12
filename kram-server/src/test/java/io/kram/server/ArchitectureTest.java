package io.kram.server;

import org.junit.jupiter.api.Test;
import java.lang.classfile.ClassFile;
import java.lang.classfile.ClassModel;
import java.lang.classfile.constantpool.ClassEntry;
import java.lang.classfile.constantpool.Utf8Entry;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.regex.Pattern;
import javax.xml.parsers.DocumentBuilderFactory;
import static org.junit.jupiter.api.Assertions.*;

class ArchitectureTest {
    private static final Map<String, Set<String>> MODULE_DEPENDENCIES = Map.of(
            "kram-engine", Set.of(),
            "kram-api", Set.of("kram-engine"),
            "kram-worker", Set.of("kram-engine"),
            "kram-persistence", Set.of("kram-engine"),
            "kram-security", Set.of("kram-engine"),
            "kram-broker", Set.of(),
            "kram-broker-setu", Set.of("kram-broker"),
            "kram-broker-kafka", Set.of("kram-broker"),
            "kram-server", Set.of("kram-engine", "kram-api", "kram-worker", "kram-persistence",
                    "kram-security", "kram-broker", "kram-broker-setu", "kram-broker-kafka"),
            "kram-benchmark", Set.of("kram-engine", "kram-worker", "kram-persistence"));
    private static final Pattern DESCRIPTOR_TYPE = Pattern.compile("L([\\w$/]+)");

    @Test void engineHasNoRuntimeMavenDependencies() throws Exception {
        var dependencies = pom("kram-engine").getElementsByTagName("dependency");
        for (int i = 0; i < dependencies.getLength(); i++) {
            var dependency = (org.w3c.dom.Element) dependencies.item(i);
            assertEquals("test", child(dependency, "scope"), "Engine must not depend on runtime libraries");
        }
    }

    @Test void moduleDependenciesPointInward() throws Exception {
        for (var module : MODULE_DEPENDENCIES.entrySet()) {
            var dependencies = pom(module.getKey()).getElementsByTagName("dependency");
            for (int i = 0; i < dependencies.getLength(); i++) {
                var dependency = (org.w3c.dom.Element) dependencies.item(i);
                if ("test".equals(child(dependency, "scope")) || !"org.rishabh".equals(child(dependency, "groupId"))) continue;
                String target = child(dependency, "artifactId");
                assertTrue(module.getValue().contains(target), module.getKey() + " must not depend on " + target);
            }
        }
    }

    @Test void compiledClassesRespectHexagonalBoundaries() throws Exception {
        // Benchmark is a composition root compiled after this module in the reactor.
        for (var module : MODULE_DEPENDENCIES.keySet()) {
            if (module.equals("kram-benchmark")) continue;
            Path classes = root().resolve(module + "/target/classes");
            assertTrue(Files.isDirectory(classes), "Build the reactor before checking " + module);
            try (var paths = Files.walk(classes)) {
                var files = paths.filter(path -> path.toString().endsWith(".class")).toList();
                assertFalse(files.isEmpty(), "No compiled production classes in " + module);
                for (var file : files) {
                    var model = ClassFile.of().parse(file);
                    String source = model.thisClass().asInternalName().replace('/', '.');
                    for (var target : dependencies(model)) verifyDependency(source, target);
                }
            }
        }
    }

    @Test void checksIncludeFullyQualifiedFieldsAndGenericSignatures() throws Exception {
        try (var bytes = getClass().getResourceAsStream("ArchitectureTest$ForbiddenInboundReference.class")) {
            assertNotNull(bytes);
            var targets = dependencies(ClassFile.of().parse(bytes.readAllBytes()));
            assertTrue(targets.contains("io.kram.engine.application.WorkflowService"));
            assertTrue(targets.contains("io.kram.engine.port.out.WorkflowRepository"));
            for (var target : List.of("io.kram.engine.application.WorkflowService", "io.kram.engine.port.out.WorkflowRepository")) {
                assertThrows(AssertionError.class, () -> verifyDependency("io.kram.server.http.Example", target));
            }
        }
        assertThrows(AssertionError.class, () -> verifyDependency("io.kram.engine.domain.Example", "java.sql.Connection"));
        assertThrows(AssertionError.class, () -> verifyDependency("io.kram.engine.port.in.Example", "io.kram.engine.port.out.WorkflowRepository"));
        assertThrows(AssertionError.class, () -> verifyDependency("io.kram.worker.Example", "io.kram.persistence.json.JsonCodec"));
        assertThrows(AssertionError.class, () -> verifyDependency("io.kram.server.messaging.Example", "io.kram.persistence.json.JsonCodec"));
    }

    private static void verifyDependency(String source, String target) {
        String reason = source + " must not depend on " + target;
        if (source.startsWith("io.kram.engine.")) {
            assertTrue(target.startsWith("java.") || target.startsWith("io.kram.engine."), reason);
            assertFalse(target.startsWith("java.sql.") || target.startsWith("java.net.")
                    || target.startsWith("java.nio.file.") || target.startsWith("java.util.concurrent."), reason);
            if (source.startsWith("io.kram.engine.domain.")) {
                assertFalse(target.startsWith("io.kram.engine.") && !target.startsWith("io.kram.engine.domain."), reason);
            } else if (source.startsWith("io.kram.engine.port.")) {
                assertFalse(target.startsWith("io.kram.engine.application."), reason);
                if (source.startsWith("io.kram.engine.port.in.")) assertFalse(target.startsWith("io.kram.engine.port.out."), reason);
                if (source.startsWith("io.kram.engine.port.out.")) assertFalse(target.startsWith("io.kram.engine.port.in."), reason);
            }
        }
        if (!target.startsWith("io.kram.")) return;
        if (source.startsWith("io.kram.api.") || source.startsWith("io.kram.worker.") || source.startsWith("io.kram.server.http.")) {
            assertFalse(target.startsWith("io.kram.engine.application.") || target.startsWith("io.kram.engine.port.out."), reason);
        }
        if (source.startsWith("io.kram.api.")) {
            assertTrue(target.startsWith("io.kram.api.") || target.startsWith("io.kram.engine."), reason);
        } else if (source.startsWith("io.kram.worker.")) {
            assertTrue(target.startsWith("io.kram.worker.") || target.startsWith("io.kram.engine."), reason);
        } else if (source.startsWith("io.kram.persistence.")) {
            assertTrue(target.startsWith("io.kram.persistence.") || target.startsWith("io.kram.engine."), reason);
            assertFalse(target.startsWith("io.kram.engine.application.") || target.startsWith("io.kram.engine.port.in."), reason);
        } else if (source.startsWith("io.kram.security.")) {
            assertTrue(target.startsWith("io.kram.security.") || target.startsWith("io.kram.engine.domain."), reason);
        } else if (source.startsWith("io.kram.broker.")) {
            assertTrue(target.startsWith("io.kram.broker."), reason);
            if (!source.startsWith("io.kram.broker.kafka.")) assertFalse(target.startsWith("io.kram.broker.kafka."), reason);
            if (!source.startsWith("io.kram.broker.setu.")) assertFalse(target.startsWith("io.kram.broker.setu."), reason);
        } else if (source.startsWith("io.kram.server.") && !compositionRoot(source)) {
            assertFalse(target.startsWith("io.kram.engine.application.") || target.startsWith("io.kram.persistence."), reason);
        }
    }

    private static boolean compositionRoot(String name) {
        return name.equals("io.kram.server.KramServerMain") || name.startsWith("io.kram.server.KramServerMain$")
                || name.equals("io.kram.server.KramOfflineMain") || name.startsWith("io.kram.server.KramOfflineMain$")
                || name.equals("io.kram.server.KramDemo") || name.startsWith("io.kram.server.KramDemo$");
    }

    private static Set<String> dependencies(ClassModel model) {
        var result = new HashSet<String>();
        for (var entry : model.constantPool()) {
            if (entry instanceof ClassEntry type && !type.asInternalName().startsWith("[")) result.add(type.asInternalName().replace('/', '.'));
            if (entry instanceof Utf8Entry text) {
                // Descriptors and generic signatures also cover types absent from ClassEntry.
                var matches = DESCRIPTOR_TYPE.matcher(text.stringValue());
                while (matches.find()) if (matches.group(1).contains("/")) result.add(matches.group(1).replace('/', '.'));
            }
        }
        return result;
    }

    private static Path root() {
        Path root = Path.of(System.getProperty("user.dir"));
        return Files.exists(root.resolve("kram-engine")) ? root : root.getParent();
    }
    private static org.w3c.dom.Document pom(String module) throws Exception {
        var factory = DocumentBuilderFactory.newInstance();
        factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
        return factory.newDocumentBuilder().parse(root().resolve(module + "/pom.xml").toFile());
    }
    private static String child(org.w3c.dom.Element element, String tag) {
        var values = element.getElementsByTagName(tag);
        return values.getLength() == 0 ? "" : values.item(0).getTextContent().strip();
    }

    private static class ForbiddenInboundReference {
        private io.kram.engine.application.WorkflowService service;
        private List<io.kram.engine.port.out.WorkflowRepository> repositories;
    }
}
