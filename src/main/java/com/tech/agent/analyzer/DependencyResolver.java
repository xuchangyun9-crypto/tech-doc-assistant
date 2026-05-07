package com.tech.agent.analyzer;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.maven.model.Model;
import org.apache.maven.model.io.xpp3.MavenXpp3Reader;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.io.File;
import java.io.FileReader;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Component
public class DependencyResolver {
    private static final Logger log = LoggerFactory.getLogger(DependencyResolver.class);

    private final ObjectMapper objectMapper = new ObjectMapper();

    public List<String> resolveMavenDependencies(List<String> pomFiles) {
        List<String> dependencies = new ArrayList<>();
        MavenXpp3Reader reader = new MavenXpp3Reader();

        for (String pomFile : pomFiles) {
            try (FileReader fr = new FileReader(pomFile)) {
                Model model = reader.read(fr);
                if (model.getDependencies() != null) {
                    for (org.apache.maven.model.Dependency dep : model.getDependencies()) {
                        String depStr = dep.getGroupId() + ":" + dep.getArtifactId() + ":" + dep.getVersion();
                        dependencies.add(depStr);
                    }
                }
            } catch (Exception e) {
                log.warn("Failed to parse pom.xml: {}", pomFile, e);
            }
        }

        return dependencies;
    }

    public List<String> resolveGradleDependencies(List<String> gradleFiles) {
        List<String> dependencies = new ArrayList<>();
        Pattern pattern = Pattern.compile("(?:implementation|api|compileOnly|runtimeOnly)\\s+['\"]([^'\"]+)['\"]");

        for (String gradleFile : gradleFiles) {
            try {
                String content = new String(Files.readAllBytes(new File(gradleFile).toPath()));
                Matcher matcher = pattern.matcher(content);
                while (matcher.find()) {
                    dependencies.add(matcher.group(1));
                }
            } catch (Exception e) {
                log.warn("Failed to parse build.gradle: {}", gradleFile, e);
            }
        }

        return dependencies;
    }

    public List<String> resolveNpmDependencies(List<String> packageJsonFiles) {
        List<String> dependencies = new ArrayList<>();

        for (String packageJsonFile : packageJsonFiles) {
            try {
                JsonNode root = objectMapper.readTree(new File(packageJsonFile));
                extractDependencies(root, "dependencies", dependencies);
                extractDependencies(root, "devDependencies", dependencies);
            } catch (Exception e) {
                log.warn("Failed to parse package.json: {}", packageJsonFile, e);
            }
        }

        return dependencies;
    }

    private void extractDependencies(JsonNode root, String field, List<String> dependencies) {
        JsonNode depsNode = root.get(field);
        if (depsNode != null) {
            Iterator<String> names = depsNode.fieldNames();
            while (names.hasNext()) {
                String name = names.next();
                String version = depsNode.get(name).asText();
                dependencies.add(name + "@" + version);
            }
        }
    }
}
