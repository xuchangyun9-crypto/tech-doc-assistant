package com.tech.agent.analyzer;

import com.github.javaparser.JavaParser;
import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.StringLiteralExpr;
import com.github.javaparser.ast.visitor.VoidVisitorAdapter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.io.File;
import java.io.FileInputStream;
import java.nio.file.Files;
import java.util.*;
import java.util.stream.Collectors;

@Component
public class CodeAnalyzer {
    private static final Logger log = LoggerFactory.getLogger(CodeAnalyzer.class);

    private static final Set<String> SPRING_ANNOTATIONS = new HashSet<>(Arrays.asList(
            "RestController", "Controller", "Service", "Component", "Repository",
            "Configuration", "Bean", "Autowired", "Qualifier", "Value",
            "RequestMapping", "GetMapping", "PostMapping", "PutMapping", "DeleteMapping",
            "PathVariable", "RequestParam", "RequestBody", "ResponseBody",
            "SpringBootApplication", "EnableConfigurationProperties", "Transactional"
    ));

    private static final Set<String> COMMON_COMPONENTS = new HashSet<>(Arrays.asList(
            "RestTemplate", "WebClient", "FeignClient", "JdbcTemplate",
            "EntityManager", "RedisTemplate", "RabbitTemplate", "KafkaTemplate",
            "MongoTemplate", "ElasticsearchRestTemplate", "RestTemplateBuilder",
            "ObjectMapper", "Gson", "JsonParser", "Yaml", "Properties"
    ));

    public AnalysisResult analyze(List<String> javaFiles) {
        AnalysisResult result = new AnalysisResult();
        JavaParser javaParser = new JavaParser();

        for (String filePath : javaFiles) {
            try {
                File file = new File(filePath);
                if (!file.exists()) continue;

                String content = new String(Files.readAllBytes(file.toPath()));
                FileInputStream in = new FileInputStream(file);
                CompilationUnit cu;
                try {
                    cu = javaParser.parse(in).getResult().orElse(null);
                } finally {
                    in.close();
                }

                if (cu == null) continue;

                String packageName = cu.getPackageDeclaration().map(pd -> pd.getNameAsString()).orElse("");

                cu.accept(new VoidVisitorAdapter<Void>() {
                    @Override
                    public void visit(ClassOrInterfaceDeclaration n, Void arg) {
                        super.visit(n, arg);

                        List<String> annotations = n.getAnnotations().stream()
                                .map(AnnotationExpr::getNameAsString)
                                .collect(Collectors.toList());

                        String componentType = detectComponentType(annotations);

                        if (componentType != null) {
                            AnalysisResult.ComponentInfo comp = new AnalysisResult.ComponentInfo();
                            comp.setType(componentType);
                            comp.setClassName(n.getNameAsString());
                            comp.setAnnotations(annotations);
                            comp.setFilePath(filePath);

                            List<String> methods = new ArrayList<>();
                            for (MethodDeclaration md : n.getMethods()) {
                                methods.add(md.getDeclarationAsString());
                            }
                            comp.setMethods(methods);

                            result.getComponents().add(comp);
                        }

                        AnalysisResult.CodeSnippet classSnippet = buildClassSnippet(packageName, filePath, content, n, annotations, componentType);
                        result.getCodeSnippets().add(classSnippet);

                        for (MethodDeclaration md : n.getMethods()) {
                            result.getCodeSnippets().add(buildMethodSnippet(packageName, filePath, content, n, md));
                        }

                        for (String knownComp : COMMON_COMPONENTS) {
                            if (content.contains(knownComp)) {
                                result.getUsedComponents().add(knownComp);

                                AnalysisResult.CodeSnippet snippet = new AnalysisResult.CodeSnippet();
                                snippet.setComponent(knownComp);
                                snippet.setFile(filePath);
                                snippet.setClassName(n.getNameAsString());
                                snippet.setKind("component_usage");
                                snippet.setCode(extractSnippetAround(content, knownComp, 10));
                                snippet.setKeywords(knownComp + " " + n.getNameAsString());
                                result.getCodeSnippets().add(snippet);
                            }
                        }
                    }
                }, null);

            } catch (Exception e) {
                log.debug("Failed to analyze: {}", filePath, e);
            }
        }

        log.info("Analysis result: {} components, {} used components, {} code snippets",
                result.getComponents().size(), result.getUsedComponents().size(), result.getCodeSnippets().size());

        return result;
    }

    private String detectComponentType(List<String> annotations) {
        for (String ann : annotations) {
            if (SPRING_ANNOTATIONS.contains(ann)) {
                return ann;
            }
        }
        return null;
    }

    private AnalysisResult.CodeSnippet buildClassSnippet(String packageName, String filePath, String content,
                                                         ClassOrInterfaceDeclaration clazz, List<String> annotations, String componentType) {
        AnalysisResult.CodeSnippet snippet = new AnalysisResult.CodeSnippet();
        snippet.setKind("class");
        snippet.setComponent(componentType != null ? componentType : "Class");
        snippet.setFile(filePath);
        snippet.setClassName(clazz.getNameAsString());
        snippet.setPackageName(packageName);
        snippet.setStartLine(clazz.getBegin().map(p -> p.line).orElse(1));
        snippet.setEndLine(clazz.getEnd().map(p -> p.line).orElse(snippet.getStartLine()));

        List<String> fields = clazz.getFields().stream()
                .map(FieldDeclaration::toString)
                .map(this::compactLine)
                .collect(Collectors.toList());
        List<String> methods = clazz.getMethods().stream()
                .map(MethodDeclaration::getDeclarationAsString)
                .collect(Collectors.toList());

        StringBuilder code = new StringBuilder();
        code.append("package ").append(packageName).append(";\n");
        code.append("class ").append(clazz.getNameAsString()).append("\n");
        code.append("annotations: ").append(String.join(", ", annotations)).append("\n");
        code.append("fields:\n");
        for (String field : fields) {
            code.append("- ").append(field).append("\n");
        }
        code.append("methods:\n");
        for (String method : methods) {
            code.append("- ").append(method).append("\n");
        }

        snippet.setCode(code.toString());
        snippet.setKeywords(buildKeywordText(packageName, clazz.getNameAsString(), annotations, fields, methods,
                collectStringLiterals(clazz), collectMethodCalls(clazz)));
        return snippet;
    }

    private AnalysisResult.CodeSnippet buildMethodSnippet(String packageName, String filePath, String content,
                                                          ClassOrInterfaceDeclaration clazz, MethodDeclaration method) {
        AnalysisResult.CodeSnippet snippet = new AnalysisResult.CodeSnippet();
        snippet.setKind("method");
        snippet.setComponent("Method");
        snippet.setFile(filePath);
        snippet.setClassName(clazz.getNameAsString());
        snippet.setMethodName(method.getNameAsString());
        snippet.setPackageName(packageName);
        snippet.setStartLine(method.getBegin().map(p -> p.line).orElse(1));
        snippet.setEndLine(method.getEnd().map(p -> p.line).orElse(snippet.getStartLine()));
        snippet.setCode(extractNodeSource(content, method));

        List<String> annotations = method.getAnnotations().stream()
                .map(AnnotationExpr::toString)
                .collect(Collectors.toList());
        List<String> params = method.getParameters().stream()
                .map(p -> p.getTypeAsString() + " " + p.getNameAsString())
                .collect(Collectors.toList());
        List<String> literals = collectStringLiterals(method);
        List<String> calls = collectMethodCalls(method);

        snippet.setKeywords(buildKeywordText(packageName, clazz.getNameAsString(), annotations, params,
                Arrays.asList(method.getNameAsString(), method.getDeclarationAsString()), literals, calls));
        return snippet;
    }

    private String buildKeywordText(Object... parts) {
        StringBuilder sb = new StringBuilder();
        for (Object part : parts) {
            if (part == null) continue;
            if (part instanceof Collection) {
                for (Object item : (Collection<?>) part) {
                    appendKeyword(sb, item);
                }
            } else {
                appendKeyword(sb, part);
            }
        }
        return sb.toString().trim();
    }

    private void appendKeyword(StringBuilder sb, Object value) {
        if (value == null) return;
        String text = String.valueOf(value);
        sb.append(text).append(' ');
        for (String token : splitCamelAndBusinessTerms(text)) {
            sb.append(token).append(' ');
        }
    }

    private List<String> splitCamelAndBusinessTerms(String text) {
        List<String> terms = new ArrayList<>();
        if (text == null) return terms;
        String normalized = text.replaceAll("([a-z])([A-Z])", "$1 $2")
                .replaceAll("[_\\-./(){};,:=+*<>\\[\\]\\\"]", " ");
        for (String token : normalized.split("\\s+")) {
            if (token.length() > 1) {
                terms.add(token);
                terms.add(token.toLowerCase());
            }
        }
        return terms;
    }

    private List<String> collectStringLiterals(Node node) {
        List<String> literals = new ArrayList<>();
        node.findAll(StringLiteralExpr.class).forEach(expr -> {
            String value = expr.getValue();
            if (value != null && value.trim().length() > 1 && value.length() <= 120) {
                literals.add(value.trim());
            }
        });
        return literals;
    }

    private List<String> collectMethodCalls(Node node) {
        List<String> calls = new ArrayList<>();
        node.findAll(MethodCallExpr.class).forEach(expr -> calls.add(expr.getNameAsString()));
        return calls;
    }

    private String extractNodeSource(String content, Node node) {
        int startLine = node.getBegin().map(p -> p.line).orElse(1);
        int endLine = node.getEnd().map(p -> p.line).orElse(startLine);
        String[] lines = content.split("\n", -1);
        StringBuilder sb = new StringBuilder();
        int start = Math.max(1, startLine);
        int end = Math.min(lines.length, endLine);
        for (int i = start; i <= end; i++) {
            sb.append(String.format("%4d", i)).append(" → ").append(lines[i - 1]).append("\n");
        }
        return sb.toString();
    }

    private String compactLine(String text) {
        if (text == null) return "";
        return text.replace("\n", " ").replaceAll("\\s+", " ").trim();
    }

    private String extractSnippetAround(String content, String keyword, int contextLines) {
        String[] lines = content.split("\n");
        int foundLine = -1;
        for (int i = 0; i < lines.length; i++) {
            if (lines[i].contains(keyword)) {
                foundLine = i;
                break;
            }
        }
        if (foundLine == -1) return "";

        int start = Math.max(0, foundLine - contextLines);
        int end = Math.min(lines.length, foundLine + contextLines + 1);

        StringBuilder sb = new StringBuilder();
        for (int i = start; i < end; i++) {
            sb.append(String.format("%4d", i + 1)).append(" → ").append(lines[i]).append("\n");
        }
        return sb.toString();
    }

    public static class AnalysisResult {
        private List<ComponentInfo> components = new ArrayList<>();
        private Set<String> usedComponents = new LinkedHashSet<>();
        private List<CodeSnippet> codeSnippets = new ArrayList<>();

        public List<ComponentInfo> getComponents() {
            return components;
        }

        public Set<String> getUsedComponents() {
            return usedComponents;
        }

        public List<CodeSnippet> getCodeSnippets() {
            return codeSnippets;
        }

        public static class ComponentInfo {
            private String type;
            private String className;
            private List<String> annotations;
            private List<String> methods;
            private String filePath;

            public String getType() { return type; }
            public void setType(String type) { this.type = type; }
            public String getClassName() { return className; }
            public void setClassName(String className) { this.className = className; }
            public List<String> getAnnotations() { return annotations; }
            public void setAnnotations(List<String> annotations) { this.annotations = annotations; }
            public List<String> getMethods() { return methods; }
            public void setMethods(List<String> methods) { this.methods = methods; }
            public String getFilePath() { return filePath; }
            public void setFilePath(String filePath) { this.filePath = filePath; }
        }

        public static class CodeSnippet {
            private String component;
            private String file;
            private String className;
            private String methodName;
            private String packageName;
            private String kind = "snippet";
            private int startLine;
            private int endLine;
            private String keywords;
            private String code;

            public String getComponent() { return component; }
            public void setComponent(String component) { this.component = component; }
            public String getFile() { return file; }
            public void setFile(String file) { this.file = file; }
            public String getClassName() { return className; }
            public void setClassName(String className) { this.className = className; }
            public String getMethodName() { return methodName; }
            public void setMethodName(String methodName) { this.methodName = methodName; }
            public String getPackageName() { return packageName; }
            public void setPackageName(String packageName) { this.packageName = packageName; }
            public String getKind() { return kind; }
            public void setKind(String kind) { this.kind = kind; }
            public int getStartLine() { return startLine; }
            public void setStartLine(int startLine) { this.startLine = startLine; }
            public int getEndLine() { return endLine; }
            public void setEndLine(int endLine) { this.endLine = endLine; }
            public String getKeywords() { return keywords; }
            public void setKeywords(String keywords) { this.keywords = keywords; }
            public String getCode() { return code; }
            public void setCode(String code) { this.code = code; }
        }
    }
}
