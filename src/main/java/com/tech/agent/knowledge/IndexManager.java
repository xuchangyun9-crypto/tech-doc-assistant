package com.tech.agent.knowledge;

import com.tech.agent.config.AgentProperties;
import org.apache.lucene.analysis.Analyzer;
import org.apache.lucene.analysis.standard.StandardAnalyzer;
import org.apache.lucene.document.*;
import org.apache.lucene.index.*;
import org.apache.lucene.queryparser.classic.MultiFieldQueryParser;
import org.apache.lucene.search.*;
import org.apache.lucene.store.FSDirectory;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import javax.annotation.PreDestroy;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.locks.ReentrantReadWriteLock;

@Component
public class IndexManager {
    private static final Logger log = LoggerFactory.getLogger(IndexManager.class);

    private static final String FIELD_TITLE = "title";
    private static final String FIELD_CONTENT = "content";
    private static final String FIELD_URL = "url";
    private static final String FIELD_TYPE = "type";
    private static final String FIELD_COMPONENT_NAME = "componentName";
    private static final String FIELD_KEYWORDS = "keywords";
    private static final String FIELD_SUMMARY = "summary";
    private static final String FIELD_KIND = "kind";
    private static final String FIELD_CLASS_NAME = "className";
    private static final String FIELD_METHOD_NAME = "methodName";
    private static final String FIELD_PACKAGE_NAME = "packageName";
    private static final String FIELD_START_LINE = "startLine";
    private static final String FIELD_END_LINE = "endLine";

    @Autowired
    private AgentProperties agentProperties;

    private IndexWriter indexWriter;
    private final Analyzer analyzer = new StandardAnalyzer();
    private final ReentrantReadWriteLock rwLock = new ReentrantReadWriteLock();
    private FSDirectory directory;

    private synchronized IndexWriter getIndexWriter() throws IOException {
        if (indexWriter != null && indexWriter.isOpen()) {
            return indexWriter;
        }
        String indexPath = agentProperties.getKnowledgeBase().getIndexPath();
        Path indexDir = Paths.get(indexPath);
        if (!Files.exists(indexDir)) {
            Files.createDirectories(indexDir);
        }

        if (directory != null) {
            try { directory.close(); } catch (Exception ignored) {}
        }

        directory = FSDirectory.open(indexDir);

        IndexWriterConfig config = new IndexWriterConfig(analyzer);
        config.setOpenMode(IndexWriterConfig.OpenMode.CREATE_OR_APPEND);
        config.setRAMBufferSizeMB(32.0);
        config.setMaxBufferedDocs(1000);

        try {
            indexWriter = new IndexWriter(directory, config);
        } catch (CorruptIndexException e) {
            log.warn("Index corrupted, rebuilding: {}", e.getMessage());
            deleteIndexFiles(indexDir);
            indexWriter = new IndexWriter(directory, config);
        }
        return indexWriter;
    }

    private void deleteIndexFiles(Path indexDir) {
        try {
            if (Files.exists(indexDir)) {
                Files.walk(indexDir)
                        .filter(Files::isRegularFile)
                        .forEach(f -> {
                            try { Files.deleteIfExists(f); } catch (Exception ignored) {}
                        });
            }
            log.info("Index files cleared for recovery");
        } catch (Exception e) {
            log.warn("Failed to clear index files: {}", e.getMessage());
        }
    }

    public void indexDocument(String title, String content, String url, String componentName) {
        rwLock.writeLock().lock();
        try {
            Document doc = buildDocument(title, content, url, "doc", componentName);
            String keywords = extractKeywords(title, content, componentName);
            doc.add(new TextField(FIELD_KEYWORDS, keywords, Field.Store.YES));
            String summary = extractSummary(content);
            doc.add(new TextField(FIELD_SUMMARY, summary, Field.Store.YES));

            IndexWriter writer = getIndexWriter();
            writer.addDocument(doc);
            writer.commit();
            log.debug("Indexed document: {} - {}", title, url);
        } catch (Exception e) {
            log.error("Failed to index document: {} - {}: {}", title, url, e.getMessage());
            handleWriteError();
        } finally {
            rwLock.writeLock().unlock();
        }
    }

    public void indexCodeSnippet(String componentName, String snippet, String filePath) {
        rwLock.writeLock().lock();
        try {
            Document doc = buildDocument("Code: " + componentName, snippet, filePath, "code_snippet", componentName);
            String keywords = componentName + " " + extractCodeKeywords(snippet);
            doc.add(new TextField(FIELD_KEYWORDS, keywords, Field.Store.YES));
            String summary = extractCodeSummary(snippet);
            doc.add(new TextField(FIELD_SUMMARY, summary, Field.Store.YES));

            IndexWriter writer = getIndexWriter();
            writer.addDocument(doc);
            writer.commit();
            log.debug("Indexed code snippet: {} - {}", componentName, filePath);
        } catch (Exception e) {
            log.error("Failed to index code snippet: {} - {}: {}", componentName, filePath, e.getMessage());
            handleWriteError();
        } finally {
            rwLock.writeLock().unlock();
        }
    }

    public void indexCodeSnippet(Map<String, String> snippet) {
        if (snippet == null) {
            return;
        }
        rwLock.writeLock().lock();
        try {
            String kind = getValue(snippet, "kind", "snippet");
            String type = "method".equals(kind) ? "code_method" : ("class".equals(kind) ? "code_class" : "code_snippet");
            String componentName = getValue(snippet, "component", "Code");
            String filePath = getValue(snippet, "file", "");
            String className = getValue(snippet, "className", "");
            String methodName = getValue(snippet, "methodName", "");
            String content = getValue(snippet, "code", "");
            String title = buildCodeTitle(kind, className, methodName, componentName);

            Document doc = buildDocument(title, content, filePath, type, componentName);
            doc.add(new StringField(FIELD_KIND, kind, Field.Store.YES));
            doc.add(new TextField(FIELD_CLASS_NAME, className, Field.Store.YES));
            doc.add(new TextField(FIELD_METHOD_NAME, methodName, Field.Store.YES));
            doc.add(new TextField(FIELD_PACKAGE_NAME, getValue(snippet, "packageName", ""), Field.Store.YES));
            doc.add(new StringField(FIELD_START_LINE, getValue(snippet, "startLine", "0"), Field.Store.YES));
            doc.add(new StringField(FIELD_END_LINE, getValue(snippet, "endLine", "0"), Field.Store.YES));
            String keywords = componentName + " " + className + " " + methodName + " " + getValue(snippet, "keywords", "") + " " + extractCodeKeywords(content);
            doc.add(new TextField(FIELD_KEYWORDS, keywords, Field.Store.YES));
            doc.add(new TextField(FIELD_SUMMARY, extractCodeSummary(content), Field.Store.YES));

            IndexWriter writer = getIndexWriter();
            writer.addDocument(doc);
            log.debug("Indexed code {}: {} - {}", kind, title, filePath);
        } catch (Exception e) {
            log.error("Failed to index code metadata: {}", e.getMessage());
            handleWriteError();
        } finally {
            rwLock.writeLock().unlock();
        }
    }

    public void commit() {
        rwLock.writeLock().lock();
        try {
            getIndexWriter().commit();
        } catch (Exception e) {
            log.warn("Index commit failed: {}", e.getMessage());
        } finally {
            rwLock.writeLock().unlock();
        }
    }

    public void clearCodeIndex() {
        rwLock.writeLock().lock();
        try {
            IndexWriter writer = getIndexWriter();
            BooleanQuery query = new BooleanQuery.Builder()
                    .add(new TermQuery(new Term(FIELD_TYPE, "code_snippet")), BooleanClause.Occur.SHOULD)
                    .add(new TermQuery(new Term(FIELD_TYPE, "code_class")), BooleanClause.Occur.SHOULD)
                    .add(new TermQuery(new Term(FIELD_TYPE, "code_method")), BooleanClause.Occur.SHOULD)
                    .build();
            writer.deleteDocuments(query);
            writer.commit();
            log.info("Code index cleared successfully");
        } catch (Exception e) {
            log.warn("Failed to clear code index: {}", e.getMessage());
        } finally {
            rwLock.writeLock().unlock();
        }
    }

    private String getValue(Map<String, String> map, String key, String defaultValue) {
        String value = map.get(key);
        return value != null ? value : defaultValue;
    }

    private String buildCodeTitle(String kind, String className, String methodName, String componentName) {
        if ("method".equals(kind)) {
            return "Method: " + className + "." + methodName;
        }
        if ("class".equals(kind)) {
            return "Class: " + className;
        }
        return "Code: " + componentName;
    }

    private Document buildDocument(String title, String content, String url, String type, String componentName) {
        Document doc = new Document();
        doc.add(new TextField(FIELD_TITLE, title != null ? title : "", Field.Store.YES));
        doc.add(new TextField(FIELD_CONTENT, content != null ? content : "", Field.Store.YES));
        doc.add(new StringField(FIELD_URL, url != null ? url : "", Field.Store.YES));
        doc.add(new StringField(FIELD_TYPE, type != null ? type : "", Field.Store.YES));
        doc.add(new TextField(FIELD_COMPONENT_NAME, componentName != null ? componentName : "", Field.Store.YES));
        return doc;
    }

    private void handleWriteError() {
        try {
            if (indexWriter != null) {
                try { indexWriter.rollback(); } catch (Exception ignored) {}
                try { indexWriter.close(); } catch (Exception ignored) {}
                indexWriter = null;
            }
            if (directory != null) {
                try { directory.close(); } catch (Exception ignored) {}
                directory = null;
            }
            getIndexWriter();
        } catch (Exception e2) {
            log.warn("Index recovery failed: {}", e2.getMessage());
        }
    }

    public List<SearchHit> search(String keyword, int maxResults) {
        List<SearchHit> results = new ArrayList<>();
        rwLock.readLock().lock();
        try {
            String indexPath = agentProperties.getKnowledgeBase().getIndexPath();
            Path indexDir = Paths.get(indexPath);
            if (!Files.exists(indexDir)) {
                return results;
            }

            try (FSDirectory searchDir = FSDirectory.open(indexDir);
                 IndexReader reader = DirectoryReader.open(searchDir)) {

                IndexSearcher searcher = new IndexSearcher(reader);
                MultiFieldQueryParser queryParser = new MultiFieldQueryParser(
                        new String[]{FIELD_TITLE, FIELD_CONTENT, FIELD_COMPONENT_NAME, FIELD_KEYWORDS, FIELD_SUMMARY,
                                FIELD_CLASS_NAME, FIELD_METHOD_NAME, FIELD_PACKAGE_NAME, FIELD_KIND}, analyzer);
                queryParser.setDefaultOperator(MultiFieldQueryParser.Operator.OR);

                Query query = queryParser.parse(keyword);
                TopDocs topDocs = searcher.search(query, maxResults);

                for (ScoreDoc scoreDoc : topDocs.scoreDocs) {
                    Document doc = searcher.doc(scoreDoc.doc);
                    SearchHit hit = new SearchHit();
                    hit.setTitle(doc.get(FIELD_TITLE));
                    hit.setContent(doc.get(FIELD_CONTENT));
                    hit.setUrl(doc.get(FIELD_URL));
                    hit.setType(doc.get(FIELD_TYPE));
                    hit.setComponentName(doc.get(FIELD_COMPONENT_NAME));
                    hit.setKind(doc.get(FIELD_KIND));
                    hit.setClassName(doc.get(FIELD_CLASS_NAME));
                    hit.setMethodName(doc.get(FIELD_METHOD_NAME));
                    hit.setPackageName(doc.get(FIELD_PACKAGE_NAME));
                    hit.setStartLine(parseInt(doc.get(FIELD_START_LINE)));
                    hit.setEndLine(parseInt(doc.get(FIELD_END_LINE)));
                    hit.setSummary(doc.get(FIELD_SUMMARY));
                    hit.setScore(scoreDoc.score);
                    results.add(hit);
                }
            }
        } catch (Exception e) {
            log.warn("Search failed for: {} - {}", keyword, e.getMessage());
        } finally {
            rwLock.readLock().unlock();
        }
        return results;
    }

    public SearchHit findByUrl(String url) {
        if (url == null || url.trim().isEmpty()) {
            return null;
        }
        rwLock.readLock().lock();
        try {
            String indexPath = agentProperties.getKnowledgeBase().getIndexPath();
            Path indexDir = Paths.get(indexPath);
            if (!Files.exists(indexDir)) {
                return null;
            }

            try (FSDirectory searchDir = FSDirectory.open(indexDir);
                 IndexReader reader = DirectoryReader.open(searchDir)) {

                IndexSearcher searcher = new IndexSearcher(reader);
                Query query = new TermQuery(new Term(FIELD_URL, url));
                TopDocs topDocs = searcher.search(query, 1);
                if (topDocs.scoreDocs.length == 0) {
                    return null;
                }
                Document doc = searcher.doc(topDocs.scoreDocs[0].doc);
                SearchHit hit = new SearchHit();
                hit.setTitle(doc.get(FIELD_TITLE));
                hit.setContent(doc.get(FIELD_CONTENT));
                hit.setUrl(doc.get(FIELD_URL));
                hit.setType(doc.get(FIELD_TYPE));
                hit.setComponentName(doc.get(FIELD_COMPONENT_NAME));
                hit.setKind(doc.get(FIELD_KIND));
                hit.setClassName(doc.get(FIELD_CLASS_NAME));
                hit.setMethodName(doc.get(FIELD_METHOD_NAME));
                hit.setPackageName(doc.get(FIELD_PACKAGE_NAME));
                hit.setStartLine(parseInt(doc.get(FIELD_START_LINE)));
                hit.setEndLine(parseInt(doc.get(FIELD_END_LINE)));
                hit.setSummary(doc.get(FIELD_SUMMARY));
                hit.setScore(topDocs.scoreDocs[0].score);
                return hit;
            }
        } catch (Exception e) {
            log.warn("Find by url failed for: {} - {}", url, e.getMessage());
            return null;
        } finally {
            rwLock.readLock().unlock();
        }
    }

    public void clearIndex() {
        rwLock.writeLock().lock();
        try {
            if (indexWriter != null) {
                try { indexWriter.close(); } catch (Exception ignored) {}
                indexWriter = null;
            }
            if (directory != null) {
                try { directory.close(); } catch (Exception ignored) {}
                directory = null;
            }
            String indexPath = agentProperties.getKnowledgeBase().getIndexPath();
            deleteIndexFiles(Paths.get(indexPath));
            getIndexWriter();
            log.info("Index cleared successfully");
        } catch (Exception e) {
            log.error("Failed to clear index: {}", e.getMessage());
        } finally {
            rwLock.writeLock().unlock();
        }
    }

    @PreDestroy
    public void close() {
        rwLock.writeLock().lock();
        try {
            if (indexWriter != null) {
                try { indexWriter.close(); } catch (Exception ignored) {}
                indexWriter = null;
            }
            if (directory != null) {
                try { directory.close(); } catch (Exception ignored) {}
                directory = null;
            }
        } finally {
            rwLock.writeLock().unlock();
        }
    }

    private int parseInt(String value) {
        if (value == null || value.isEmpty()) {
            return 0;
        }
        try {
            return Integer.parseInt(value);
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private String extractKeywords(String title, String content, String componentName) {
        StringBuilder keywords = new StringBuilder();
        if (title != null) keywords.append(title).append(" ");
        if (componentName != null && !componentName.isEmpty()) keywords.append(componentName).append(" ");

        if (content != null) {
            String lower = content.toLowerCase();
            String[][] conceptPatterns = {
                    {"登录", "login authentication signin 认证 授权 登陆"},
                    {"用户", "user account 用户信息 当前用户 获取用户 登录人"},
                    {"权限", "permission role authority 角色 授权 访问控制 RBAC"},
                    {"组织", "organization org department 部门 组织结构 机构"},
                    {"配置", "configuration config properties yaml 设置"},
                    {"数据库", "database db datasource connection jdbc 连接池"},
                    {"缓存", "cache redis 缓存 过期 TTL"},
                    {"消息", "message queue kafka rabbitmq 消息队列"},
                    {"接口", "api endpoint rest controller 接口 请求"},
                    {"文件", "file upload download 文件上传 文件下载"},
                    {"定时任务", "schedule cron job task 定时 调度"},
                    {"日志", "log logging 日志 记录 trace"},
                    {"事务", "transaction 事务 提交 回滚"},
                    {"异常", "exception error 异常 错误 处理"},
                    {"验证", "validation validator 校验 参数验证"},
                    {"序列化", "serialization json xml 序列化 反序列化"},
                    {"安全", "security ssl https 安全 加密 证书"},
                    {"搜索", "search query lucene elasticsearch 检索 查询"},
                    {"邮件", "email mail smtp 邮件 发送"},
                    {"导出", "export import excel csv 导出 导入"},
            };
            for (String[] pattern : conceptPatterns) {
                String[] terms = pattern[1].split("\\s+");
                for (String term : terms) {
                    if (lower.contains(term.toLowerCase())) {
                        keywords.append(pattern[0]).append(" ").append(term).append(" ");
                        break;
                    }
                }
            }
            String[] lines = content.split("\n");
            for (String line : lines) {
                String trimmed = line.trim();
                if (trimmed.startsWith("#") && trimmed.length() > 1 && trimmed.length() < 100) {
                    keywords.append(trimmed.replace("#", "").trim()).append(" ");
                }
            }
        }
        return keywords.toString().trim();
    }

    private String extractSummary(String content) {
        if (content == null || content.isEmpty()) return "";
        StringBuilder summary = new StringBuilder();
        String[] lines = content.split("\n");
        int count = 0;
        for (String line : lines) {
            String trimmed = line.trim();
            if (trimmed.isEmpty() || trimmed.startsWith("```") || trimmed.startsWith("|")) continue;
            if (trimmed.startsWith("#")) {
                summary.append(trimmed.replace("#", "").trim()).append(". ");
            } else if (trimmed.length() > 20 && count < 5) {
                summary.append(trimmed).append(" ");
                count++;
            }
            if (summary.length() > 500) break;
        }
        return summary.toString().trim();
    }

    private String extractCodeKeywords(String code) {
        if (code == null || code.isEmpty()) return "";
        StringBuilder keywords = new StringBuilder();
        String[] patterns = {
                "@RestController", "@Controller", "@Service", "@Component", "@Repository",
                "@Configuration", "@Bean", "@Autowired", "@Resource",
                "@RequestMapping", "@GetMapping", "@PostMapping", "@PutMapping", "@DeleteMapping",
                "@PreAuthorize", "@Secured", "@RolesAllowed",
                "RestTemplate", "WebClient", "FeignClient", "JdbcTemplate",
                "RedisTemplate", "RabbitTemplate", "KafkaTemplate",
                "ObjectMapper", "EntityManager", "SessionFactory",
                "getCurrentUser", "getLoginUser", "getAuthenticatedUser",
                "getOrganization", "getDepartment", "getUserInfo",
                "Authentication", "SecurityContext", "Principal",
                "UserDetails", "UserDetailsService"
        };
        if (code != null) {
            for (String pattern : patterns) {
                if (code.contains(pattern)) {
                    keywords.append(pattern.replace("@", "").replace("get", "获取")).append(" ");
                }
            }
        }
        return keywords.toString().trim();
    }

    private String extractCodeSummary(String code) {
        if (code == null || code.isEmpty()) return "";
        String[] lines = code.split("\n");
        StringBuilder summary = new StringBuilder();
        for (String line : lines) {
            String trimmed = line.trim();
            if ((trimmed.startsWith("public ") || trimmed.startsWith("private ") || trimmed.startsWith("protected "))
                    && trimmed.contains("(") && !trimmed.contains("=")) {
                summary.append(trimmed).append(" ");
            }
            if (summary.length() > 300) break;
        }
        return summary.toString().trim();
    }

    public static class SearchHit {
        private String title;
        private String content;
        private String url;
        private String type;
        private String componentName;
        private String kind;
        private String className;
        private String methodName;
        private String packageName;
        private int startLine;
        private int endLine;
        private String summary;
        private float score;

        public String getTitle() { return title; }
        public void setTitle(String title) { this.title = title; }
        public String getContent() { return content; }
        public void setContent(String content) { this.content = content; }
        public String getUrl() { return url; }
        public void setUrl(String url) { this.url = url; }
        public String getType() { return type; }
        public void setType(String type) { this.type = type; }
        public String getComponentName() { return componentName; }
        public void setComponentName(String componentName) { this.componentName = componentName; }
        public String getKind() { return kind; }
        public void setKind(String kind) { this.kind = kind; }
        public String getClassName() { return className; }
        public void setClassName(String className) { this.className = className; }
        public String getMethodName() { return methodName; }
        public void setMethodName(String methodName) { this.methodName = methodName; }
        public String getPackageName() { return packageName; }
        public void setPackageName(String packageName) { this.packageName = packageName; }
        public int getStartLine() { return startLine; }
        public void setStartLine(int startLine) { this.startLine = startLine; }
        public int getEndLine() { return endLine; }
        public void setEndLine(int endLine) { this.endLine = endLine; }
        public String getSummary() { return summary; }
        public void setSummary(String summary) { this.summary = summary; }
        public float getScore() { return score; }
        public void setScore(float score) { this.score = score; }
    }
}
