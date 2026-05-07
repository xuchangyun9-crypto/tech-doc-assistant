package com.tech.agent.analyzer;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;

@Component
public class ProjectScanner {
    private static final Logger log = LoggerFactory.getLogger(ProjectScanner.class);

    public ScanResult scan(String rootPath) {
        ScanResult result = new ScanResult();
        Path root = Paths.get(rootPath);

        if (!Files.exists(root) || !Files.isDirectory(root)) {
            log.warn("Invalid project root path: {}", rootPath);
            return result;
        }

        try {
            Files.walk(root)
                    .filter(Files::isRegularFile)
                    .forEach(p -> {
                        String name = p.getFileName().toString().toLowerCase();
                        if (name.equals("pom.xml")) {
                            result.getPomFiles().add(p.toString());
                        } else if (name.equals("build.gradle") || name.equals("build.gradle.kts")) {
                            result.getGradleFiles().add(p.toString());
                        } else if (name.equals("package.json")) {
                            result.getPackageJsonFiles().add(p.toString());
                        } else if (name.endsWith(".java")) {
                            result.getJavaFiles().add(p.toString());
                        }
                    });
        } catch (Exception e) {
            log.error("Failed to scan project: {}", rootPath, e);
        }

        log.info("Scan result: {} pom.xml, {} build.gradle, {} package.json, {} .java files",
                result.getPomFiles().size(), result.getGradleFiles().size(),
                result.getPackageJsonFiles().size(), result.getJavaFiles().size());

        return result;
    }

    public String detectBuildTool(ScanResult result) {
        if (!result.getPomFiles().isEmpty()) {
            return "maven";
        }
        if (!result.getGradleFiles().isEmpty()) {
            return "gradle";
        }
        if (!result.getPackageJsonFiles().isEmpty()) {
            return "npm";
        }
        return "unknown";
    }

    public static class ScanResult {
        private List<String> pomFiles = new ArrayList<>();
        private List<String> gradleFiles = new ArrayList<>();
        private List<String> packageJsonFiles = new ArrayList<>();
        private List<String> javaFiles = new ArrayList<>();

        public List<String> getPomFiles() {
            return pomFiles;
        }

        public List<String> getGradleFiles() {
            return gradleFiles;
        }

        public List<String> getPackageJsonFiles() {
            return packageJsonFiles;
        }

        public List<String> getJavaFiles() {
            return javaFiles;
        }
    }
}
