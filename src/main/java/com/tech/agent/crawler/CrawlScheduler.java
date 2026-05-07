package com.tech.agent.crawler;

import com.tech.agent.config.AgentProperties;
import com.tech.agent.knowledge.IndexManager;
import org.apache.commons.io.FileUtils;
import org.apache.http.client.config.RequestConfig;
import org.apache.http.client.methods.CloseableHttpResponse;
import org.apache.http.client.methods.HttpGet;
import org.apache.http.impl.client.CloseableHttpClient;
import org.apache.http.util.EntityUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.io.File;
import java.io.IOException;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.*;
import java.util.concurrent.*;

@Component
public class CrawlScheduler {
    private static final Logger log = LoggerFactory.getLogger(CrawlScheduler.class);

    private static final RequestConfig FETCH_CONFIG = RequestConfig.custom()
            .setConnectTimeout(15000)
            .setSocketTimeout(20000)
            .setConnectionRequestTimeout(5000)
            .setRedirectsEnabled(true)
            .build();

    private static final int MAX_PAGES_PER_SITE = 80;

    private volatile boolean loginSuccessful = false;

    @Autowired
    private AgentProperties agentProperties;

    @Autowired
    private PageProcessor pageProcessor;

    @Autowired
    private IndexManager indexManager;

    @Autowired
    private LoginService loginService;

    @Autowired
    private SpaRendererService spaRendererService;

    private final Map<String, CrawlTaskInfo> taskMap = new ConcurrentHashMap<>();
    private ExecutorService executorService;

    public String startCrawl() {
        String taskId = UUID.randomUUID().toString();
        CrawlTaskInfo taskInfo = new CrawlTaskInfo(taskId);
        taskMap.put(taskId, taskInfo);

        executorService = Executors.newFixedThreadPool(3);
        executorService.submit(() -> executeCrawl(taskInfo));
        executorService.shutdown();

        return taskId;
    }

    private void executeCrawl(CrawlTaskInfo taskInfo) {
        taskInfo.setStatus("RUNNING");
        taskInfo.setStartTime(System.currentTimeMillis());

        try (CloseableHttpClient httpClient = loginService.buildHttpClient()) {
            String documentRoot = agentProperties.getKnowledgeBase().getDocumentRoot();
            Path docsPath = Paths.get(documentRoot);
            if (!Files.exists(docsPath)) {
                Files.createDirectories(docsPath);
            }

            loginSuccessful = false;

            for (AgentProperties.SiteConfig siteConfig : agentProperties.getCrawler().getSites()) {
                if (siteConfig.isLoginEnabled()) {
                    taskInfo.addLog("Performing login for site: " + siteConfig.getName());
                    boolean loginSuccess = loginService.login(httpClient, siteConfig);
                    if (loginSuccess) {
                        taskInfo.addLog("Login successful for site: " + siteConfig.getName());
                        loginSuccessful = true;
                        taskInfo.addLog("Initializing ChromeDriver for SPA rendering...");
                        boolean spaInitOk = spaRendererService.init();
                        taskInfo.addLog(spaInitOk ? "ChromeDriver initialized" : "ChromeDriver init failed, will use HTTP-only mode");
                    } else {
                        taskInfo.addLog("Login failed for site: " + siteConfig.getName() + ", continuing without authentication");
                    }
                }
                crawlSite(httpClient, siteConfig, taskInfo, documentRoot);
            }

            taskInfo.setStatus("COMPLETED");
        } catch (Exception e) {
            log.error("Crawl failed", e);
            taskInfo.setStatus("FAILED");
            taskInfo.setMessage(e.getMessage());
        } finally {
            taskInfo.setEndTime(System.currentTimeMillis());
        }
    }

    private void crawlSite(CloseableHttpClient httpClient, AgentProperties.SiteConfig siteConfig, CrawlTaskInfo taskInfo, String documentRoot) {
        Map<String, String> visited = new ConcurrentHashMap<>();
        Set<String> queued = ConcurrentHashMap.newKeySet();
        LinkedBlockingQueue<CrawlTask> queue = new LinkedBlockingQueue<>();

        queue.add(new CrawlTask(siteConfig.getEntryUrl(), 0, siteConfig.getName(), siteConfig.getAllowedDomains(), siteConfig.getMaxDepth()));
        taskInfo.addLog("Starting crawl for site: " + siteConfig.getName() + " - " + siteConfig.getEntryUrl());

        if (siteConfig.isRecrawl()) {
            deleteSiteDocuments(siteConfig.getName(), documentRoot, taskInfo);
        }

        int consecutiveFailures = 0;
        final int MAX_FAILURES = 5;

        while (!queue.isEmpty()) {
            CrawlTask crawlTask = queue.poll();
            if (crawlTask == null) continue;

            if (taskInfo.getTotalProcessed() >= MAX_PAGES_PER_SITE) {
                taskInfo.addLog("Reached max page limit (" + MAX_PAGES_PER_SITE + "), stopping");
                break;
            }

            String url = crawlTask.getUrl();
            String normUrl = normalizeUrl(url);
            if (normUrl != null && visited.containsKey(normUrl)) continue;
            if (normUrl != null) visited.put(normUrl, url);

            try { Thread.sleep(500); } catch (InterruptedException e) { Thread.currentThread().interrupt(); break; }

            try {
                log.info("Crawling: {} (depth: {})", url, crawlTask.getDepth());
                taskInfo.addLog("Crawling: " + url);

                String html = fetchPage(httpClient, url);

                if (html == null) {
                    consecutiveFailures++;
                    taskInfo.addLog("Failed to fetch: " + url);
                    if (consecutiveFailures >= MAX_FAILURES) {
                        taskInfo.addLog("Too many consecutive failures, stopping");
                        break;
                    }
                    continue;
                }

                if (isLoginPage(html)) {
                    if (loginSuccessful) {
                        taskInfo.addLog("Login page after login, skipping: " + url);
                        consecutiveFailures++;
                        continue;
                    }
                    taskInfo.addLog("Login page detected, skipping: " + url);
                    continue;
                }

                if (isSpaPage(url, html)) {
                    taskInfo.addLog("SPA page detected, rendering: " + url);
                    String renderedHtml = spaRendererService.render(url);
                    if (renderedHtml != null && renderedHtml.length() > html.length()) {
                        taskInfo.addLog("Rendered from " + html.length() + " to " + renderedHtml.length() + " chars");
                        html = renderedHtml;
                    } else {
                        taskInfo.addLog("SPA render returned same or less content (" + (renderedHtml != null ? renderedHtml.length() : "null") + " vs " + html.length() + ")");
                    }

                    if (isLoginPage(html)) {
                        taskInfo.addLog("Rendered page looks like login page, skipping: " + url);
                        consecutiveFailures++;
                        continue;
                    }
                }

                consecutiveFailures = 0;

                if (html.length() < 200) {
                    taskInfo.addLog("Page too short, skipping: " + url);
                    continue;
                }

                PageProcessor.ProcessedPage page = pageProcessor.process(html, url, crawlTask.getSiteName(), crawlTask.getAllowedDomains(), crawlTask.getDepth(), crawlTask.getMaxDepth());

                if (page.getTitle() == null || page.getTitle().equals("Untitled") || page.getMarkdown().length() < 10) {
                    taskInfo.addLog("No meaningful content, skipping: " + url + " (title=" + page.getTitle() + ", mdLen=" + page.getMarkdown().length() + ")");
                    continue;
                }

                saveMarkdown(page, documentRoot);
                indexManager.indexDocument(page.getTitle(), page.getMarkdown(), page.getUrl(), crawlTask.getSiteName());

                taskInfo.incrementProcessed();
                taskInfo.addLog("Saved: " + page.getTitle() + " (" + page.getMarkdown().length() + " chars)");

                for (String link : page.getLinks()) {
                    String normalizedLink = normalizeUrl(link);
                    if (normalizedLink != null && !visited.containsKey(normalizedLink) && !queued.contains(normalizedLink)) {
                        queued.add(normalizedLink);
                        queue.add(new CrawlTask(link, crawlTask.getDepth() + 1, crawlTask.getSiteName(), crawlTask.getAllowedDomains(), crawlTask.getMaxDepth()));
                    }
                }
            } catch (Exception e) {
                log.warn("Failed: {} - {}", url, e.getMessage());
                taskInfo.addLog("Failed: " + url + " - " + e.getMessage());
                consecutiveFailures++;
            }
        }

        taskInfo.addLog("Finished. Visited: " + visited.size() + ", Saved: " + taskInfo.getTotalProcessed());
    }

    private void deleteSiteDocuments(String siteName, String documentRoot, CrawlTaskInfo taskInfo) {
        File siteDir = new File(documentRoot, sanitizeFileName(siteName));
        if (!siteDir.exists()) {
            return;
        }
        try {
            FileUtils.deleteDirectory(siteDir);
            taskInfo.addLog("Recrawl enabled, cleared old documents for site: " + siteName);
        } catch (IOException e) {
            taskInfo.addLog("Failed to clear old documents for site: " + siteName + " - " + e.getMessage());
        }
    }

    private String normalizeUrl(String url) {
        if (url == null || url.trim().isEmpty()) return null;
        try {
            String decoded = URLDecoder.decode(url, "UTF-8");

            int hashIdx = decoded.indexOf('#');
            if (hashIdx >= 0) {
                String hashPart = decoded.substring(hashIdx + 1);
                int qIdx = hashPart.indexOf('?');
                if (qIdx >= 0) {
                    hashPart = hashPart.substring(0, qIdx);
                }
                hashPart = hashPart.replaceAll("[?&]id=[^&]*", "");

                int secondHash = hashPart.indexOf('#');
                if (secondHash >= 0) hashPart = hashPart.substring(0, secondHash);

                decoded = decoded.substring(0, hashIdx + 1) + hashPart;
            }

            while (decoded.endsWith("/")) {
                decoded = decoded.substring(0, decoded.length() - 1);
            }

            return decoded.toLowerCase();
        } catch (Exception e) {
            return url.toLowerCase();
        }
    }

    private String fetchPage(CloseableHttpClient httpClient, String url) {
        String cleanUrl = stripHashFragment(url);
        try {
            HttpGet httpGet = new HttpGet(cleanUrl);
            httpGet.setConfig(FETCH_CONFIG);
            httpGet.setHeader("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8");
            httpGet.setHeader("Accept-Language", "zh-CN,zh;q=0.9,en;q=0.8");
            httpGet.setHeader("Cache-Control", "no-cache");

            try (CloseableHttpResponse response = httpClient.execute(httpGet)) {
                int statusCode = response.getStatusLine().getStatusCode();
                if (statusCode != 200) {
                    if (statusCode == 302 || statusCode == 301) {
                        String location = response.getFirstHeader("Location") != null
                                ? response.getFirstHeader("Location").getValue() : "";
                        if (location.contains("/cas/") || location.contains("cas/login")) {
                            log.info("Redirect to CAS: {}", location);
                        }
                    }
                    return null;
                }
                String html = EntityUtils.toString(response.getEntity(), StandardCharsets.UTF_8);
                log.info("Fetched {} bytes from: {}", html.length(), cleanUrl);
                return html;
            }
        } catch (Exception e) {
            log.warn("Fetch failed: {} - {}", cleanUrl, e.getMessage());
            return null;
        }
    }

    private void saveMarkdown(PageProcessor.ProcessedPage page, String documentRoot) throws IOException {
        String siteDir = documentRoot + File.separator + sanitizeFileName(page.getSiteName());
        Path dirPath = Paths.get(siteDir);
        if (!Files.exists(dirPath)) {
            Files.createDirectories(dirPath);
        }

        String fileName = sanitizeUrlToFileName(page.getUrl()) + ".md";
        Path filePath = dirPath.resolve(fileName);
        FileUtils.writeStringToFile(filePath.toFile(), page.getMarkdown(), StandardCharsets.UTF_8);
        log.debug("Saved: {}", filePath);
    }

    private String sanitizeFileName(String name) {
        return name.replaceAll("[\\\\/:*?\"<>|]", "_");
    }

    private String stripHashFragment(String url) {
        if (url == null) return "";
        int hashIdx = url.indexOf('#');
        return hashIdx >= 0 ? url.substring(0, hashIdx) : url;
    }

    private boolean isLoginPage(String html) {
        if (html == null || html.length() < 100) return false;
        String lower = html.toLowerCase();
        boolean hasRealCasForm = lower.contains("name=\"lt\"") && lower.contains("name=\"execution\"")
                && (lower.contains("type=\"password\"") || lower.contains("type='password'"));
        if (hasRealCasForm) return true;
        boolean hasFullPasswordInput = lower.contains("type=\"password\"") || lower.contains("type='password'");
        if (hasFullPasswordInput && html.length() < 1500 && !loginSuccessful) return true;
        return false;
    }

    private boolean isSpaPage(String url, String html) {
        if (url != null && url.contains("#")) return true;
        if (html != null && html.length() < 10000) {
            String lower = html.toLowerCase();
            return lower.contains("vue") || lower.contains("react")
                    || lower.contains("single-spa") || lower.contains("angular")
                    || lower.contains("createApp") || lower.contains("createWebHashHistory");
        }
        return false;
    }

    private String sanitizeUrlToFileName(String url) {
        try {
            String decoded = URLDecoder.decode(url, "UTF-8");
            String hashPart = "";
            String urlNoHash = decoded;
            int hashIdx = decoded.indexOf('#');
            if (hashIdx >= 0) {
                String rawHash = decoded.substring(hashIdx);
                hashPart = rawHash.replaceAll("[\\\\/:*?\"<>|]", "_").replace('#', '_');
                urlNoHash = decoded.substring(0, hashIdx);
            }
            URI uri = new URI(urlNoHash);
            String path = uri.getPath();
            if (path == null || path.isEmpty() || path.equals("/")) path = "/index";
            path = path.replaceAll("^/+", "").replaceAll("/+$", "");
            path = path.replaceAll("[\\\\/:*?\"<>|]", "_");
            String base = path.replace('/', '_');
            if (hashPart.length() > 120) {
                hashPart = hashPart.substring(0, 120);
            }
            if (!hashPart.isEmpty()) {
                return base + hashPart;
            }
            return base;
        } catch (Exception e) {
            return Integer.toHexString(url.hashCode());
        }
    }

    public CrawlTaskInfo getTaskStatus(String taskId) {
        return taskMap.get(taskId);
    }

    public static class CrawlTaskInfo {
        private final String taskId;
        private volatile String status = "PENDING";
        private volatile String message = "";
        private long startTime;
        private long endTime;
        private int totalProcessed = 0;
        private final List<String> logs = Collections.synchronizedList(new ArrayList<>());

        public CrawlTaskInfo(String taskId) { this.taskId = taskId; }
        public String getTaskId() { return taskId; }
        public String getStatus() { return status; }
        public void setStatus(String status) { this.status = status; }
        public String getMessage() { return message; }
        public void setMessage(String message) { this.message = message; }
        public long getStartTime() { return startTime; }
        public void setStartTime(long startTime) { this.startTime = startTime; }
        public long getEndTime() { return endTime; }
        public void setEndTime(long endTime) { this.endTime = endTime; }
        public int getTotalProcessed() { return totalProcessed; }
        public synchronized void incrementProcessed() { totalProcessed++; }
        public List<String> getLogs() { return new ArrayList<>(logs); }
        public void addLog(String logEntry) {
            logs.add(logEntry);
            if (logs.size() > 500) logs.remove(0);
        }
    }

    static class CrawlTask {
        private final String url;
        private final int depth;
        private final String siteName;
        private final List<String> allowedDomains;
        private final int maxDepth;

        CrawlTask(String url, int depth, String siteName, List<String> allowedDomains, int maxDepth) {
            this.url = url;
            this.depth = depth;
            this.siteName = siteName;
            this.allowedDomains = allowedDomains;
            this.maxDepth = maxDepth;
        }
        public String getUrl() { return url; }
        public int getDepth() { return depth; }
        public String getSiteName() { return siteName; }
        public List<String> getAllowedDomains() { return allowedDomains; }
        public int getMaxDepth() { return maxDepth; }
    }
}
