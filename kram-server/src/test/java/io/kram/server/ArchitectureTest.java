package io.kram.server;

import org.junit.jupiter.api.Test;
import java.nio.file.Files;
import java.nio.file.Path;
import javax.xml.parsers.DocumentBuilderFactory;
import static org.junit.jupiter.api.Assertions.*;

class ArchitectureTest {
    @Test
    void engineHasNoRuntimeMavenDependencies() throws Exception {
        Path root = Path.of(System.getProperty("user.dir"));
        if (!Files.exists(root.resolve("kram-engine"))) root = root.getParent();
        var factory = DocumentBuilderFactory.newInstance();
        factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
        var pom = factory.newDocumentBuilder().parse(root.resolve("kram-engine/pom.xml").toFile());
        var dependencies = pom.getElementsByTagName("dependency");
        for (int i = 0; i < dependencies.getLength(); i++) {
            var dependency = (org.w3c.dom.Element) dependencies.item(i);
            var scopes = dependency.getElementsByTagName("scope");
            assertEquals(1, scopes.getLength(), "Engine dependency must explicitly be test scoped");
            assertEquals("test", scopes.item(0).getTextContent(), "Engine must not depend on runtime libraries");
        }
    }

    @Test
    void coreImportsOnlyJdkAndItsOwnTypes() throws Exception {
        Path root = Path.of(System.getProperty("user.dir"));
        if (!Files.exists(root.resolve("kram-engine"))) root = root.getParent();
        try (var sources = Files.walk(root.resolve("kram-engine/src/main/java"))) {
            var files = sources.filter(path -> path.toString().endsWith(".java")).toList();
            assertFalse(files.isEmpty());
            for (var file : files) {
                for (var line : Files.readAllLines(file)) {
                    String text = line.strip();
                    if (!text.startsWith("import ")) continue;
                    assertTrue(text.startsWith("import java.") || text.startsWith("import io.kram.engine."),
                            () -> "Core depends on an external adapter: " + file + ": " + text);
                    if (file.toString().contains("domain")) {
                        assertFalse(text.startsWith("import io.kram.engine.application.") || text.startsWith("import io.kram.engine.port."),
                                "Domain must not depend on application or ports");
                    }
                }
            }
        }
    }
}
