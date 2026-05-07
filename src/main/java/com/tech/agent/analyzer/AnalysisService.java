package com.tech.agent.analyzer;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tech.agent.config.AgentProperties;
import com.tech.agent.knowledge.IndexManager;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

@Component
public class AnalysisService {
    private static final Logger log = LoggerFactory.getLogger(AnalysisService.class);

    @Autowired
    private AgentProperties agentProperties;

    @Autowired
    private ProjectScanner projectScanner;

    @Autowired
    private DependencyResolver dependencyResolver;

    @Autowired
    private CodeAnalyzer codeAnalyzer;

    @Autowired
    private IndexManager indexManager;

    private final ObjectMapper objectMapper = new ObjectMapper();

    private final Map<String, AnalysisTaskInfo> taskMap = new ConcurrentHashMap<>();

    private volatile ProjectAnalysisResult lastResult;

    public String startAnalysis() {
        String taskId = UUID.randomUUID().toString();
        AnalysisTaskInfo taskInfo = new AnalysisTaskInfo(taskId);
        taskMap.put(taskId, taskInfo);

        new Thread(() -> executeAnalysis(taskInfo)).start();

        return taskId;
    }

    private void executeAnalysis(AnalysisTaskInfo taskInfo) {
        taskInfo.setStatus("RUNNING");
        taskInfo.setStartTime(System.currentTimeMillis());

        try {
            String rootPath = agentProperties.getLocalProject().getRootPath();
            if (rootPath == null || rootPath.isEmpty()) {
                taskInfo.setStatus("FAILED");
                taskInfo.setMessage("Local project root path not configured");
                return;
            }

            taskInfo.addLog("Scanning project: " + rootPath);
            ProjectScanner.ScanResult scanResult = projectScanner.scan(rootPath);
            String buildTool = projectScanner.detectBuildTool(scanResult);

            taskInfo.addLog("Detected build tool: " + buildTool);

            List<String> dependencies = new ArrayList<>();
            if ("maven".equals(buildTool)) {
                dependencies = dependencyResolver.resolveMavenDependencies(scanResult.getPomFiles());
            } else if ("gradle".equals(buildTool)) {
                dependencies = dependencyResolver.resolveGradleDependencies(scanResult.getGradleFiles());
            } else if ("npm".equals(buildTool)) {
                dependencies = dependencyResolver.resolveNpmDependencies(scanResult.getPackageJsonFiles());
            }

            taskInfo.addLog("Found " + dependencies.size() + " dependencies");

            taskInfo.addLog("Analyzing code structure...");
            CodeAnalyzer.AnalysisResult codeResult = codeAnalyzer.analyze(scanResult.getJavaFiles());

            taskInfo.addLog("Found " + codeResult.getComponents().size() + " components");
            taskInfo.addLog("Found " + codeResult.getUsedComponents().size() + " used third-party components");

            ProjectAnalysisResult result = new ProjectAnalysisResult();
            result.setProjectName(new File(rootPath).getName());
            result.setBuildTool(buildTool);
            result.setDependencies(dependencies);
            result.setComponents(convertComponents(codeResult.getComponents()));
            result.setUsedComponents(new ArrayList<>(codeResult.getUsedComponents()));
            result.setCodeSnippets(convertSnippets(codeResult.getCodeSnippets()));

            saveAnalysisResult(result);

            indexManager.clearCodeIndex();
            for (Map<String, String> snippet : result.getCodeSnippets()) {
                indexManager.indexCodeSnippet(snippet);
            }
            indexManager.commit();

            lastResult = result;
            taskInfo.setStatus("COMPLETED");
            taskInfo.addLog("Analysis completed successfully");
        } catch (Exception e) {
            log.error("Analysis failed", e);
            taskInfo.setStatus("FAILED");
            taskInfo.setMessage(e.getMessage());
        } finally {
            taskInfo.setEndTime(System.currentTimeMillis());
        }
    }

    private void saveAnalysisResult(ProjectAnalysisResult result) throws Exception {
        String indexPath = agentProperties.getKnowledgeBase().getIndexPath();
        Path dirPath = Paths.get(indexPath).getParent();
        if (!Files.exists(dirPath)) {
            Files.createDirectories(dirPath);
        }

        Path jsonPath = dirPath.resolve("project-analysis.json");
        objectMapper.writerWithDefaultPrettyPrinter().writeValue(jsonPath.toFile(), result);
        log.info("Analysis result saved to {}", jsonPath);
    }

    public ProjectAnalysisResult getLastResult() {
        if (lastResult != null) {
            return lastResult;
        }
        try {
            String indexPath = agentProperties.getKnowledgeBase().getIndexPath();
            Path jsonPath = Paths.get(indexPath).getParent().resolve("project-analysis.json");
            if (Files.exists(jsonPath)) {
                lastResult = objectMapper.readValue(jsonPath.toFile(), ProjectAnalysisResult.class);
            }
        } catch (Exception e) {
            log.debug("No previous analysis result found");
        }
        return lastResult;
    }

    private List<Map<String, Object>> convertComponents(List<CodeAnalyzer.AnalysisResult.ComponentInfo> components) {
        List<Map<String, Object>> list = new ArrayList<>();
        for (CodeAnalyzer.AnalysisResult.ComponentInfo comp : components) {
            Map<String, Object> map = new LinkedHashMap<>();
            map.put("type", comp.getType());
            map.put("className", comp.getClassName());
            map.put("annotations", comp.getAnnotations());
            map.put("methods", comp.getMethods());
            map.put("filePath", comp.getFilePath());
            list.add(map);
        }
        return list;
    }

    private List<Map<String, String>> convertSnippets(List<CodeAnalyzer.AnalysisResult.CodeSnippet> snippets) {
        List<Map<String, String>> list = new ArrayList<>();
        for (CodeAnalyzer.AnalysisResult.CodeSnippet snippet : snippets) {
            Map<String, String> map = new LinkedHashMap<>();
            map.put("component", snippet.getComponent());
            map.put("file", snippet.getFile());
            map.put("className", snippet.getClassName());
            map.put("methodName", snippet.getMethodName());
            map.put("packageName", snippet.getPackageName());
            map.put("kind", snippet.getKind());
            map.put("startLine", String.valueOf(snippet.getStartLine()));
            map.put("endLine", String.valueOf(snippet.getEndLine()));
            map.put("keywords", snippet.getKeywords());
            map.put("code", snippet.getCode());
            list.add(map);
        }
        return list;
    }

    public AnalysisTaskInfo getTaskStatus(String taskId) {
        return taskMap.get(taskId);
    }

    public static class AnalysisTaskInfo {
        private final String taskId;
        private volatile String status = "PENDING";
        private volatile String message = "";
        private long startTime;
        private long endTime;
        private final List<String> logs = Collections.synchronizedList(new ArrayList<>());

        public AnalysisTaskInfo(String taskId) {
            this.taskId = taskId;
        }

        public String getTaskId() { return taskId; }
        public String getStatus() { return status; }
        public void setStatus(String status) { this.status = status; }
        public String getMessage() { return message; }
        public void setMessage(String message) { this.message = message; }
        public long getStartTime() { return startTime; }
        public void setStartTime(long startTime) { this.startTime = startTime; }
        public long getEndTime() { return endTime; }
        public void setEndTime(long endTime) { this.endTime = endTime; }
        public List<String> getLogs() { return new ArrayList<>(logs); }
        public void addLog(String logEntry) {
            logs.add(logEntry);
            if (logs.size() > 500) logs.remove(0);
        }
    }

    public static class ProjectAnalysisResult {
        private String projectName;
        private String buildTool;
        private List<String> dependencies;
        private List<Map<String, Object>> components;
        private List<String> usedComponents;
        private List<Map<String, String>> codeSnippets;

        public String getProjectName() { return projectName; }
        public void setProjectName(String projectName) { this.projectName = projectName; }
        public String getBuildTool() { return buildTool; }
        public void setBuildTool(String buildTool) { this.buildTool = buildTool; }
        public List<String> getDependencies() { return dependencies; }
        public void setDependencies(List<String> dependencies) { this.dependencies = dependencies; }
        public List<Map<String, Object>> getComponents() { return components; }
        public void setComponents(List<Map<String, Object>> components) { this.components = components; }
        public List<String> getUsedComponents() { return usedComponents; }
        public void setUsedComponents(List<String> usedComponents) { this.usedComponents = usedComponents; }
        public List<Map<String, String>> getCodeSnippets() { return codeSnippets; }
        public void setCodeSnippets(List<Map<String, String>> codeSnippets) { this.codeSnippets = codeSnippets; }
    }
}
